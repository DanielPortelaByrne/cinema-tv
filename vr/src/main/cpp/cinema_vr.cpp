// Cinema VR's OpenXR layer: instance, session, EGL context, one swapchain per eye, controller actions and the frame
// loop's begin/end. Nothing is drawn here. Kotlin draws into the swapchain textures this hands out, with GLES on the same
// thread (the EGL context made here is current on it). Every function is called from that one render thread.
//
// Written against the OpenXR 1.0 core API and two Khronos extensions every Quest runtime has
// (XR_KHR_opengl_es_enable, XR_KHR_android_create_instance). No vendor SDK, no private API.

#include <jni.h>
#include <android/log.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>

#define XR_USE_PLATFORM_ANDROID
#define XR_USE_GRAPHICS_API_OPENGL_ES
#include <openxr/openxr.h>
#include <openxr/openxr_platform.h>

#include <cstring>
#include <string>
#include <vector>

#define TAG "CinemaVrXr"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

namespace {

struct EyeSwapchain {
    XrSwapchain handle = XR_NULL_HANDLE;
    std::vector<XrSwapchainImageOpenGLESKHR> images;
    uint32_t acquired = 0;
    bool holding = false;
};

enum Button { BTN_A = 1, BTN_B = 2, BTN_X = 4, BTN_Y = 8, BTN_MENU = 16, BTN_LSTICK = 32, BTN_RSTICK = 64 };

struct State {
    JavaVM* vm = nullptr;
    jobject activity = nullptr;

    EGLDisplay display = EGL_NO_DISPLAY;
    EGLConfig config = nullptr;
    EGLContext context = EGL_NO_CONTEXT;
    EGLSurface surface = EGL_NO_SURFACE;

    XrInstance instance = XR_NULL_HANDLE;
    XrSystemId system = XR_NULL_SYSTEM_ID;
    XrSession session = XR_NULL_HANDLE;
    XrSpace local = XR_NULL_HANDLE;
    XrSpace view = XR_NULL_HANDLE;
    XrSessionState sessionState = XR_SESSION_STATE_UNKNOWN;
    bool running = false;
    bool exitRequested = false;
    bool recentered = false;

    XrViewConfigurationView configViews[2]{};
    XrView views[2]{};
    EyeSwapchain eyes[2];
    int64_t format = 0;
    bool srgb = false;
    XrFrameState frame{XR_TYPE_FRAME_STATE};
    bool frameBegun = false;
    bool viewsValid = false;

    XrActionSet actionSet = XR_NULL_HANDLE;
    XrAction aimPose = XR_NULL_HANDLE, trigger = XR_NULL_HANDLE, squeeze = XR_NULL_HANDLE, stick = XR_NULL_HANDLE;
    XrAction buttonA = XR_NULL_HANDLE, buttonB = XR_NULL_HANDLE, buttonX = XR_NULL_HANDLE, buttonY = XR_NULL_HANDLE;
    XrAction menu = XR_NULL_HANDLE, stickClick = XR_NULL_HANDLE, haptic = XR_NULL_HANDLE;
    XrPath hands[2]{};
    XrSpace aimSpace[2]{XR_NULL_HANDLE, XR_NULL_HANDLE};
};

State g;
std::string lastError;

bool ok(XrResult r, const char* what) {
    if (XR_SUCCEEDED(r)) return true;
    char text[XR_MAX_RESULT_STRING_SIZE] = {0};
    if (g.instance != XR_NULL_HANDLE) xrResultToString(g.instance, r, text);
    lastError = std::string(what) + " failed (" + (text[0] ? text : std::to_string(r)) + ")";
    LOGW("%s", lastError.c_str());
    return false;
}

XrPath path(const char* s) {
    XrPath p = XR_NULL_PATH;
    xrStringToPath(g.instance, s, &p);
    return p;
}

bool createAction(const char* name, const char* label, XrActionType type, XrAction* out, bool perHand) {
    XrActionCreateInfo info{XR_TYPE_ACTION_CREATE_INFO};
    info.actionType = type;
    std::strncpy(info.actionName, name, XR_MAX_ACTION_NAME_SIZE - 1);
    std::strncpy(info.localizedActionName, label, XR_MAX_LOCALIZED_ACTION_NAME_SIZE - 1);
    if (perHand) { info.countSubactionPaths = 2; info.subactionPaths = g.hands; }
    return ok(xrCreateAction(g.actionSet, &info, out), name);
}

void suggest(const char* profile, const std::vector<std::pair<XrAction, const char*>>& binds) {
    std::vector<XrActionSuggestedBinding> b;
    for (auto& p : binds) b.push_back({p.first, path(p.second)});
    XrInteractionProfileSuggestedBinding s{XR_TYPE_INTERACTION_PROFILE_SUGGESTED_BINDING};
    s.interactionProfile = path(profile);
    s.countSuggestedBindings = (uint32_t)b.size();
    s.suggestedBindings = b.data();
    if (XR_FAILED(xrSuggestInteractionProfileBindings(g.instance, &s))) LOGW("bindings for %s were not accepted", profile);
}

bool setUpActions() {
    XrActionSetCreateInfo setInfo{XR_TYPE_ACTION_SET_CREATE_INFO};
    std::strcpy(setInfo.actionSetName, "cinema");
    std::strcpy(setInfo.localizedActionSetName, "Cinema");
    if (!ok(xrCreateActionSet(g.instance, &setInfo, &g.actionSet), "xrCreateActionSet")) return false;
    g.hands[0] = path("/user/hand/left");
    g.hands[1] = path("/user/hand/right");
    bool all = createAction("aim", "Point", XR_ACTION_TYPE_POSE_INPUT, &g.aimPose, true)
        && createAction("trigger", "Select", XR_ACTION_TYPE_FLOAT_INPUT, &g.trigger, true)
        && createAction("squeeze", "Grip", XR_ACTION_TYPE_FLOAT_INPUT, &g.squeeze, true)
        && createAction("stick", "Thumbstick", XR_ACTION_TYPE_VECTOR2F_INPUT, &g.stick, true)
        && createAction("stick_click", "Thumbstick press", XR_ACTION_TYPE_BOOLEAN_INPUT, &g.stickClick, true)
        && createAction("button_a", "A", XR_ACTION_TYPE_BOOLEAN_INPUT, &g.buttonA, false)
        && createAction("button_b", "B", XR_ACTION_TYPE_BOOLEAN_INPUT, &g.buttonB, false)
        && createAction("button_x", "X", XR_ACTION_TYPE_BOOLEAN_INPUT, &g.buttonX, false)
        && createAction("button_y", "Y", XR_ACTION_TYPE_BOOLEAN_INPUT, &g.buttonY, false)
        && createAction("menu", "Menu", XR_ACTION_TYPE_BOOLEAN_INPUT, &g.menu, false)
        && createAction("haptic", "Vibrate", XR_ACTION_TYPE_VIBRATION_OUTPUT, &g.haptic, true);
    if (!all) return false;

    suggest("/interaction_profiles/oculus/touch_controller", {
        {g.aimPose, "/user/hand/left/input/aim/pose"}, {g.aimPose, "/user/hand/right/input/aim/pose"},
        {g.trigger, "/user/hand/left/input/trigger/value"}, {g.trigger, "/user/hand/right/input/trigger/value"},
        {g.squeeze, "/user/hand/left/input/squeeze/value"}, {g.squeeze, "/user/hand/right/input/squeeze/value"},
        {g.stick, "/user/hand/left/input/thumbstick"}, {g.stick, "/user/hand/right/input/thumbstick"},
        {g.stickClick, "/user/hand/left/input/thumbstick/click"}, {g.stickClick, "/user/hand/right/input/thumbstick/click"},
        {g.buttonA, "/user/hand/right/input/a/click"}, {g.buttonB, "/user/hand/right/input/b/click"},
        {g.buttonX, "/user/hand/left/input/x/click"}, {g.buttonY, "/user/hand/left/input/y/click"},
        {g.menu, "/user/hand/left/input/menu/click"},
        {g.haptic, "/user/hand/left/output/haptic"}, {g.haptic, "/user/hand/right/output/haptic"},
    });
    // Any other controller the runtime offers: pointing and selecting still work.
    suggest("/interaction_profiles/khr/simple_controller", {
        {g.aimPose, "/user/hand/left/input/aim/pose"}, {g.aimPose, "/user/hand/right/input/aim/pose"},
        {g.trigger, "/user/hand/left/input/select/click"}, {g.trigger, "/user/hand/right/input/select/click"},
        {g.menu, "/user/hand/left/input/menu/click"}, {g.buttonB, "/user/hand/right/input/menu/click"},
        {g.haptic, "/user/hand/left/output/haptic"}, {g.haptic, "/user/hand/right/output/haptic"},
    });
    return true;
}

bool setUpEgl() {
    g.display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (g.display == EGL_NO_DISPLAY || !eglInitialize(g.display, nullptr, nullptr)) { lastError = "EGL could not start"; return false; }
    const EGLint attribs[] = {EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_DEPTH_SIZE, 0,
                              EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR, EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_NONE};
    EGLint count = 0;
    if (!eglChooseConfig(g.display, attribs, &g.config, 1, &count) || count == 0) { lastError = "no EGL config for GLES 3"; return false; }
    const EGLint ctx[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    g.context = eglCreateContext(g.display, g.config, EGL_NO_CONTEXT, ctx);
    if (g.context == EGL_NO_CONTEXT) { lastError = "no GLES 3 context"; return false; }
    const EGLint pb[] = {EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE};
    g.surface = eglCreatePbufferSurface(g.display, g.config, pb);
    if (!eglMakeCurrent(g.display, g.surface, g.surface, g.context)) { lastError = "EGL context could not be made current"; return false; }
    return true;
}

bool hasExtension(const std::vector<XrExtensionProperties>& list, const char* name) {
    for (auto& e : list) if (std::strcmp(e.extensionName, name) == 0) return true;
    return false;
}

bool setUp(JNIEnv* env, jobject activity) {
    env->GetJavaVM(&g.vm);
    g.activity = env->NewGlobalRef(activity);

    PFN_xrInitializeLoaderKHR initLoader = nullptr;
    if (XR_SUCCEEDED(xrGetInstanceProcAddr(XR_NULL_HANDLE, "xrInitializeLoaderKHR", (PFN_xrVoidFunction*)&initLoader)) && initLoader) {
        XrLoaderInitInfoAndroidKHR li{XR_TYPE_LOADER_INIT_INFO_ANDROID_KHR};
        li.applicationVM = g.vm;
        li.applicationContext = g.activity;
        initLoader((const XrLoaderInitInfoBaseHeaderKHR*)&li);
    }

    uint32_t n = 0;
    xrEnumerateInstanceExtensionProperties(nullptr, 0, &n, nullptr);
    std::vector<XrExtensionProperties> exts(n, {XR_TYPE_EXTENSION_PROPERTIES});
    xrEnumerateInstanceExtensionProperties(nullptr, n, &n, exts.data());
    if (!hasExtension(exts, XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME)) { lastError = "this headset's OpenXR runtime has no OpenGL ES support"; return false; }
    std::vector<const char*> enable = {XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME};
    if (hasExtension(exts, XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME)) enable.push_back(XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME);

    XrInstanceCreateInfoAndroidKHR android{XR_TYPE_INSTANCE_CREATE_INFO_ANDROID_KHR};
    android.applicationVM = g.vm;
    android.applicationActivity = g.activity;
    XrInstanceCreateInfo ci{XR_TYPE_INSTANCE_CREATE_INFO};
    ci.next = &android;
    std::strcpy(ci.applicationInfo.applicationName, "Cinema VR");
    ci.applicationInfo.applicationVersion = 1;
    std::strcpy(ci.applicationInfo.engineName, "Cinema");
    ci.applicationInfo.engineVersion = 1;
    ci.applicationInfo.apiVersion = XR_MAKE_VERSION(1, 0, 34);
    ci.enabledExtensionCount = (uint32_t)enable.size();
    ci.enabledExtensionNames = enable.data();
    if (!ok(xrCreateInstance(&ci, &g.instance), "xrCreateInstance")) return false;

    XrSystemGetInfo si{XR_TYPE_SYSTEM_GET_INFO};
    si.formFactor = XR_FORM_FACTOR_HEAD_MOUNTED_DISPLAY;
    if (!ok(xrGetSystem(g.instance, &si, &g.system), "xrGetSystem")) return false;

    uint32_t viewCount = 0;
    xrEnumerateViewConfigurationViews(g.instance, g.system, XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO, 0, &viewCount, nullptr);
    if (viewCount != 2) { lastError = "the headset does not offer a stereo view"; return false; }
    for (auto& v : g.configViews) v = {XR_TYPE_VIEW_CONFIGURATION_VIEW};
    if (!ok(xrEnumerateViewConfigurationViews(g.instance, g.system, XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO, 2, &viewCount, g.configViews), "views")) return false;

    PFN_xrGetOpenGLESGraphicsRequirementsKHR requirements = nullptr;
    xrGetInstanceProcAddr(g.instance, "xrGetOpenGLESGraphicsRequirementsKHR", (PFN_xrVoidFunction*)&requirements);
    XrGraphicsRequirementsOpenGLESKHR req{XR_TYPE_GRAPHICS_REQUIREMENTS_OPENGL_ES_KHR};
    if (!requirements || !ok(requirements(g.instance, g.system, &req), "graphics requirements")) return false;

    if (!setUpEgl()) return false;

    XrGraphicsBindingOpenGLESAndroidKHR binding{XR_TYPE_GRAPHICS_BINDING_OPENGL_ES_ANDROID_KHR};
    binding.display = g.display;
    binding.config = g.config;
    binding.context = g.context;
    XrSessionCreateInfo sc{XR_TYPE_SESSION_CREATE_INFO};
    sc.next = &binding;
    sc.systemId = g.system;
    if (!ok(xrCreateSession(g.instance, &sc, &g.session), "xrCreateSession")) return false;

    XrReferenceSpaceCreateInfo rs{XR_TYPE_REFERENCE_SPACE_CREATE_INFO};
    rs.poseInReferenceSpace.orientation.w = 1.0f;
    rs.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_LOCAL;
    if (!ok(xrCreateReferenceSpace(g.session, &rs, &g.local), "local space")) return false;
    rs.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_VIEW;
    if (!ok(xrCreateReferenceSpace(g.session, &rs, &g.view), "view space")) return false;

    if (!setUpActions()) return false;
    for (int h = 0; h < 2; h++) {
        XrActionSpaceCreateInfo as{XR_TYPE_ACTION_SPACE_CREATE_INFO};
        as.action = g.aimPose;
        as.subactionPath = g.hands[h];
        as.poseInActionSpace.orientation.w = 1.0f;
        if (!ok(xrCreateActionSpace(g.session, &as, &g.aimSpace[h]), "aim space")) return false;
    }
    XrSessionActionSetsAttachInfo attach{XR_TYPE_SESSION_ACTION_SETS_ATTACH_INFO};
    attach.countActionSets = 1;
    attach.actionSets = &g.actionSet;
    if (!ok(xrAttachSessionActionSets(g.session, &attach), "attach actions")) return false;

    // sRGB when offered: the compositor then blends in linear light, and the shaders linearise what they sample.
    uint32_t fc = 0;
    xrEnumerateSwapchainFormats(g.session, 0, &fc, nullptr);
    std::vector<int64_t> formats(fc);
    xrEnumerateSwapchainFormats(g.session, fc, &fc, formats.data());
    for (int64_t f : formats) if (f == GL_SRGB8_ALPHA8) { g.format = f; g.srgb = true; }
    if (!g.srgb) for (int64_t f : formats) if (f == GL_RGBA8) g.format = f;
    if (g.format == 0 && !formats.empty()) g.format = formats[0];

    for (int e = 0; e < 2; e++) {
        XrSwapchainCreateInfo sw{XR_TYPE_SWAPCHAIN_CREATE_INFO};
        sw.usageFlags = XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT | XR_SWAPCHAIN_USAGE_SAMPLED_BIT;
        sw.format = g.format;
        sw.sampleCount = 1;
        sw.width = g.configViews[e].recommendedImageRectWidth;
        sw.height = g.configViews[e].recommendedImageRectHeight;
        sw.faceCount = 1;
        sw.arraySize = 1;
        sw.mipCount = 1;
        if (!ok(xrCreateSwapchain(g.session, &sw, &g.eyes[e].handle), "xrCreateSwapchain")) return false;
        uint32_t ic = 0;
        xrEnumerateSwapchainImages(g.eyes[e].handle, 0, &ic, nullptr);
        g.eyes[e].images.assign(ic, {XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR});
        if (!ok(xrEnumerateSwapchainImages(g.eyes[e].handle, ic, &ic, (XrSwapchainImageBaseHeader*)g.eyes[e].images.data()), "swapchain images")) return false;
    }
    for (auto& v : g.views) v = {XR_TYPE_VIEW};
    LOGI("OpenXR ready: %ux%u per eye, %s", g.configViews[0].recommendedImageRectWidth, g.configViews[0].recommendedImageRectHeight, g.srgb ? "sRGB" : "linear");
    return true;
}

void tearDown(JNIEnv* env) {
    for (auto& e : g.eyes) if (e.handle != XR_NULL_HANDLE) { xrDestroySwapchain(e.handle); e = EyeSwapchain(); }
    for (auto& s : g.aimSpace) if (s != XR_NULL_HANDLE) { xrDestroySpace(s); s = XR_NULL_HANDLE; }
    if (g.view != XR_NULL_HANDLE) xrDestroySpace(g.view);
    if (g.local != XR_NULL_HANDLE) xrDestroySpace(g.local);
    if (g.actionSet != XR_NULL_HANDLE) xrDestroyActionSet(g.actionSet);
    if (g.session != XR_NULL_HANDLE) xrDestroySession(g.session);
    if (g.instance != XR_NULL_HANDLE) xrDestroyInstance(g.instance);
    if (g.display != EGL_NO_DISPLAY) {
        eglMakeCurrent(g.display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (g.surface != EGL_NO_SURFACE) eglDestroySurface(g.display, g.surface);
        if (g.context != EGL_NO_CONTEXT) eglDestroyContext(g.display, g.context);
        eglTerminate(g.display);
    }
    if (g.activity && env) env->DeleteGlobalRef(g.activity);
    g = State();
}

void writePose(float* out, const XrPosef& p) {
    out[0] = p.orientation.x; out[1] = p.orientation.y; out[2] = p.orientation.z; out[3] = p.orientation.w;
    out[4] = p.position.x; out[5] = p.position.y; out[6] = p.position.z;
}

bool boolState(XrAction a, XrPath sub) {
    XrActionStateGetInfo gi{XR_TYPE_ACTION_STATE_GET_INFO};
    gi.action = a;
    gi.subactionPath = sub;
    XrActionStateBoolean s{XR_TYPE_ACTION_STATE_BOOLEAN};
    return XR_SUCCEEDED(xrGetActionStateBoolean(g.session, &gi, &s)) && s.isActive && s.currentState;
}

float floatState(XrAction a, XrPath sub) {
    XrActionStateGetInfo gi{XR_TYPE_ACTION_STATE_GET_INFO};
    gi.action = a;
    gi.subactionPath = sub;
    XrActionStateFloat s{XR_TYPE_ACTION_STATE_FLOAT};
    return XR_SUCCEEDED(xrGetActionStateFloat(g.session, &gi, &s)) && s.isActive ? s.currentState : 0.0f;
}

XrVector2f stickState(XrPath sub) {
    XrActionStateGetInfo gi{XR_TYPE_ACTION_STATE_GET_INFO};
    gi.action = g.stick;
    gi.subactionPath = sub;
    XrActionStateVector2f s{XR_TYPE_ACTION_STATE_VECTOR2F};
    if (XR_SUCCEEDED(xrGetActionStateVector2f(g.session, &gi, &s)) && s.isActive) return s.currentState;
    return {0, 0};
}

} // namespace

// The frame record handed to Kotlin (FloatArray, see XrBridge.kt for the same layout).
enum {
    F_EYE0 = 0, F_FOV0 = 7, F_EYE1 = 11, F_FOV1 = 18, F_HEAD = 22, F_AIM_L = 29, F_AIM_R = 36, F_AIM_L_OK = 43, F_AIM_R_OK = 44,
    F_TRIGGER_L = 45, F_TRIGGER_R = 46, F_SQUEEZE_L = 47, F_SQUEEZE_R = 48, F_STICK_L = 49, F_STICK_R = 51, F_BUTTONS = 53,
    F_TIME_MS = 54, F_SIZE = 56
};

extern "C" {

JNIEXPORT jstring JNICALL Java_com_danielportelabyrne_cinema_vr_xr_XrBridge_nativeCreate(JNIEnv* env, jobject, jobject activity) {
    if (g.instance != XR_NULL_HANDLE) return nullptr;
    lastError.clear();
    if (setUp(env, activity)) return nullptr;
    std::string reason = lastError.empty() ? "OpenXR could not start" : lastError;
    tearDown(env);
    return env->NewStringUTF(reason.c_str());
}

/** width, height, sRGB (1/0), images per eye. */
JNIEXPORT void JNICALL Java_com_danielportelabyrne_cinema_vr_xr_XrBridge_nativeSwapchainInfo(JNIEnv* env, jobject, jintArray out) {
    jint v[4] = {(jint)g.configViews[0].recommendedImageRectWidth, (jint)g.configViews[0].recommendedImageRectHeight, g.srgb ? 1 : 0,
                 (jint)g.eyes[0].images.size()};
    env->SetIntArrayRegion(out, 0, 4, v);
}

/** Handles pending OpenXR events. Bits: 1 running, 2 exit, 4 focused, 8 visible, 16 the runtime recentred. */
JNIEXPORT jint JNICALL Java_com_danielportelabyrne_cinema_vr_xr_XrBridge_nativePoll(JNIEnv*, jobject) {
    if (g.instance == XR_NULL_HANDLE) return 2;
    XrEventDataBuffer ev{XR_TYPE_EVENT_DATA_BUFFER};
    while (xrPollEvent(g.instance, &ev) == XR_SUCCESS) {
        switch (ev.type) {
            case XR_TYPE_EVENT_DATA_SESSION_STATE_CHANGED: {
                auto* s = (XrEventDataSessionStateChanged*)&ev;
                g.sessionState = s->state;
                if (s->state == XR_SESSION_STATE_READY) {
                    XrSessionBeginInfo bi{XR_TYPE_SESSION_BEGIN_INFO};
                    bi.primaryViewConfigurationType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
                    g.running = ok(xrBeginSession(g.session, &bi), "xrBeginSession");
                } else if (s->state == XR_SESSION_STATE_STOPPING) {
                    xrEndSession(g.session);
                    g.running = false;
                } else if (s->state == XR_SESSION_STATE_EXITING || s->state == XR_SESSION_STATE_LOSS_PENDING) {
                    g.exitRequested = true;
                }
                break;
            }
            case XR_TYPE_EVENT_DATA_INSTANCE_LOSS_PENDING: g.exitRequested = true; break;
            case XR_TYPE_EVENT_DATA_REFERENCE_SPACE_CHANGE_PENDING: g.recentered = true; break;
            default: break;
        }
        ev = {XR_TYPE_EVENT_DATA_BUFFER};
    }
    jint bits = 0;
    if (g.running) bits |= 1;
    if (g.exitRequested) bits |= 2;
    if (g.sessionState == XR_SESSION_STATE_FOCUSED) bits |= 4;
    if (g.sessionState == XR_SESSION_STATE_VISIBLE || g.sessionState == XR_SESSION_STATE_FOCUSED) bits |= 8;
    if (g.recentered) { bits |= 16; g.recentered = false; }
    return bits;
}

/**
 * Waits for and begins a frame. 0: no frame (session not running); 1: a frame to end without drawing; 2: draw into
 * textures[0] and textures[1], with the eyes, head and controllers in [out].
 */
JNIEXPORT jint JNICALL Java_com_danielportelabyrne_cinema_vr_xr_XrBridge_nativeBeginFrame(JNIEnv* env, jobject, jfloatArray out, jintArray textures) {
    if (!g.running) return 0;
    XrFrameWaitInfo wi{XR_TYPE_FRAME_WAIT_INFO};
    g.frame = {XR_TYPE_FRAME_STATE};
    if (!ok(xrWaitFrame(g.session, &wi, &g.frame), "xrWaitFrame")) return 0;
    XrFrameBeginInfo bi{XR_TYPE_FRAME_BEGIN_INFO};
    if (XR_FAILED(xrBeginFrame(g.session, &bi))) return 0;
    g.frameBegun = true;
    g.viewsValid = false;
    if (!g.frame.shouldRender) return 1;

    float f[F_SIZE] = {0};
    XrViewLocateInfo li{XR_TYPE_VIEW_LOCATE_INFO};
    li.viewConfigurationType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
    li.displayTime = g.frame.predictedDisplayTime;
    li.space = g.local;
    XrViewState vs{XR_TYPE_VIEW_STATE};
    uint32_t count = 0;
    if (XR_FAILED(xrLocateViews(g.session, &li, &vs, 2, &count, g.views)) ||
        !(vs.viewStateFlags & XR_VIEW_STATE_ORIENTATION_VALID_BIT)) return 1;
    g.viewsValid = true;
    for (int e = 0; e < 2; e++) {
        writePose(f + (e == 0 ? F_EYE0 : F_EYE1), g.views[e].pose);
        float* fov = f + (e == 0 ? F_FOV0 : F_FOV1);
        fov[0] = g.views[e].fov.angleLeft; fov[1] = g.views[e].fov.angleRight; fov[2] = g.views[e].fov.angleUp; fov[3] = g.views[e].fov.angleDown;
    }
    XrSpaceLocation head{XR_TYPE_SPACE_LOCATION};
    if (XR_SUCCEEDED(xrLocateSpace(g.view, g.local, g.frame.predictedDisplayTime, &head))) writePose(f + F_HEAD, head.pose);

    if (g.sessionState == XR_SESSION_STATE_FOCUSED) {
        XrActiveActionSet active{g.actionSet, XR_NULL_PATH};
        XrActionsSyncInfo sync{XR_TYPE_ACTIONS_SYNC_INFO};
        sync.countActiveActionSets = 1;
        sync.activeActionSets = &active;
        if (XR_SUCCEEDED(xrSyncActions(g.session, &sync))) {
            for (int h = 0; h < 2; h++) {
                XrSpaceLocation aim{XR_TYPE_SPACE_LOCATION};
                if (XR_SUCCEEDED(xrLocateSpace(g.aimSpace[h], g.local, g.frame.predictedDisplayTime, &aim)) &&
                    (aim.locationFlags & XR_SPACE_LOCATION_ORIENTATION_VALID_BIT) && (aim.locationFlags & XR_SPACE_LOCATION_POSITION_VALID_BIT)) {
                    writePose(f + (h == 0 ? F_AIM_L : F_AIM_R), aim.pose);
                    f[h == 0 ? F_AIM_L_OK : F_AIM_R_OK] = 1.0f;
                }
                f[F_TRIGGER_L + h] = floatState(g.trigger, g.hands[h]);
                f[F_SQUEEZE_L + h] = floatState(g.squeeze, g.hands[h]);
                XrVector2f s = stickState(g.hands[h]);
                f[(h == 0 ? F_STICK_L : F_STICK_R)] = s.x;
                f[(h == 0 ? F_STICK_L : F_STICK_R) + 1] = s.y;
            }
            int buttons = 0;
            if (boolState(g.buttonA, XR_NULL_PATH)) buttons |= BTN_A;
            if (boolState(g.buttonB, XR_NULL_PATH)) buttons |= BTN_B;
            if (boolState(g.buttonX, XR_NULL_PATH)) buttons |= BTN_X;
            if (boolState(g.buttonY, XR_NULL_PATH)) buttons |= BTN_Y;
            if (boolState(g.menu, XR_NULL_PATH)) buttons |= BTN_MENU;
            if (boolState(g.stickClick, g.hands[0])) buttons |= BTN_LSTICK;
            if (boolState(g.stickClick, g.hands[1])) buttons |= BTN_RSTICK;
            f[F_BUTTONS] = (float)buttons;
        }
    }
    f[F_TIME_MS] = (float)((g.frame.predictedDisplayTime / 1000000) % 1000000);

    jint tex[2] = {0, 0};
    for (int e = 0; e < 2; e++) {
        XrSwapchainImageAcquireInfo ai{XR_TYPE_SWAPCHAIN_IMAGE_ACQUIRE_INFO};
        if (!ok(xrAcquireSwapchainImage(g.eyes[e].handle, &ai, &g.eyes[e].acquired), "acquire")) return 1;
        g.eyes[e].holding = true;
        XrSwapchainImageWaitInfo wait{XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO};
        wait.timeout = XR_INFINITE_DURATION;
        if (!ok(xrWaitSwapchainImage(g.eyes[e].handle, &wait), "wait image")) return 1;
        tex[e] = (jint)g.eyes[e].images[g.eyes[e].acquired].image;
    }
    env->SetFloatArrayRegion(out, 0, F_SIZE, f);
    env->SetIntArrayRegion(textures, 0, 2, tex);
    return 2;
}

/** Ends the frame begun by nativeBeginFrame; [drawn] says whether the eye textures hold a picture to show. */
JNIEXPORT void JNICALL Java_com_danielportelabyrne_cinema_vr_xr_XrBridge_nativeEndFrame(JNIEnv*, jobject, jboolean drawn) {
    if (!g.frameBegun) return;
    g.frameBegun = false;
    bool released = true;
    for (auto& e : g.eyes) if (e.holding) {
        XrSwapchainImageReleaseInfo ri{XR_TYPE_SWAPCHAIN_IMAGE_RELEASE_INFO};
        if (XR_FAILED(xrReleaseSwapchainImage(e.handle, &ri))) released = false;
        e.holding = false;
    } else released = false;

    XrCompositionLayerProjectionView pv[2];
    XrCompositionLayerProjection layer{XR_TYPE_COMPOSITION_LAYER_PROJECTION};
    const XrCompositionLayerBaseHeader* layers[1] = {(const XrCompositionLayerBaseHeader*)&layer};
    XrFrameEndInfo ei{XR_TYPE_FRAME_END_INFO};
    ei.displayTime = g.frame.predictedDisplayTime;
    ei.environmentBlendMode = XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
    if (drawn && released && g.viewsValid && g.frame.shouldRender) {
        for (int e = 0; e < 2; e++) {
            pv[e] = {XR_TYPE_COMPOSITION_LAYER_PROJECTION_VIEW};
            pv[e].pose = g.views[e].pose;
            pv[e].fov = g.views[e].fov;
            pv[e].subImage.swapchain = g.eyes[e].handle;
            pv[e].subImage.imageRect.extent = {(int32_t)g.configViews[e].recommendedImageRectWidth, (int32_t)g.configViews[e].recommendedImageRectHeight};
        }
        layer.space = g.local;
        layer.viewCount = 2;
        layer.views = pv;
        ei.layerCount = 1;
        ei.layers = layers;
    }
    ok(xrEndFrame(g.session, &ei), "xrEndFrame");
}

JNIEXPORT void JNICALL Java_com_danielportelabyrne_cinema_vr_xr_XrBridge_nativeHaptic(JNIEnv*, jobject, jint hand, jfloat amplitude, jfloat seconds) {
    if (g.session == XR_NULL_HANDLE || g.sessionState != XR_SESSION_STATE_FOCUSED) return;
    XrHapticVibration v{XR_TYPE_HAPTIC_VIBRATION};
    v.amplitude = amplitude;
    v.duration = (XrDuration)(seconds * 1e9f);
    v.frequency = XR_FREQUENCY_UNSPECIFIED;
    XrHapticActionInfo hi{XR_TYPE_HAPTIC_ACTION_INFO};
    hi.action = g.haptic;
    hi.subactionPath = g.hands[hand == 0 ? 0 : 1];
    xrApplyHapticFeedback(g.session, &hi, (const XrHapticBaseHeader*)&v);
}

/** Asks the runtime to end the session (the app is closing); poll then reports exit. */
JNIEXPORT void JNICALL Java_com_danielportelabyrne_cinema_vr_xr_XrBridge_nativeRequestExit(JNIEnv*, jobject) {
    if (g.session != XR_NULL_HANDLE && g.running) xrRequestExitSession(g.session);
    else g.exitRequested = true;
}

JNIEXPORT void JNICALL Java_com_danielportelabyrne_cinema_vr_xr_XrBridge_nativeDestroy(JNIEnv* env, jobject) {
    tearDown(env);
}

} // extern "C"
