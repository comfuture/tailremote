/*
 * JNI bridge between com.tailremote.android.rtc.TailRtc and the in-tree TailRTC C engine.
 *
 * TailRTC raises its callbacks on its own I/O thread, so that thread is attached to the VM
 * lazily and detached by a pthread key destructor when the session is destroyed.
 */
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include <tailrtc.h>

#define ANSWER_CAP 32768

typedef struct bridge_s {
    tailrtc_t *rtc;
    jobject owner; /* global ref to the Kotlin TailRtc instance */
} bridge_t;

static JavaVM *g_vm;
static pthread_key_t g_env_key;
static jmethodID g_on_connected;
static jmethodID g_on_disconnected;
static jmethodID g_on_request_keyframe;
static jmethodID g_on_target_bitrate;
static jmethodID g_on_datachannel_open;
static jmethodID g_on_datachannel_message;

static void detach_thread(void *unused)
{
    (void)unused;
    if (g_vm) {
        (*g_vm)->DetachCurrentThread(g_vm);
    }
}

static JNIEnv *callback_env(void)
{
    JNIEnv *env = NULL;
    if ((*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK) {
        return env;
    }
    JavaVMAttachArgs args = {JNI_VERSION_1_6, "tailrtc-io", NULL};
    if ((*g_vm)->AttachCurrentThread(g_vm, &env, &args) != JNI_OK) {
        return NULL;
    }
    pthread_setspecific(g_env_key, (void *)1);
    return env;
}

static void clear_exception(JNIEnv *env)
{
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }
}

static void call_void(void *ud, jmethodID method)
{
    bridge_t *b = (bridge_t *)ud;
    JNIEnv *env = callback_env();
    if (!env) {
        return;
    }
    (*env)->CallVoidMethod(env, b->owner, method);
    clear_exception(env);
}

static void on_connected(void *ud) { call_void(ud, g_on_connected); }
static void on_disconnected(void *ud) { call_void(ud, g_on_disconnected); }
static void on_request_keyframe(void *ud) { call_void(ud, g_on_request_keyframe); }

static void on_target_bitrate(void *ud, uint32_t bps)
{
    bridge_t *b = (bridge_t *)ud;
    JNIEnv *env = callback_env();
    if (!env) {
        return;
    }
    (*env)->CallVoidMethod(env, b->owner, g_on_target_bitrate, (jint)(bps > INT32_MAX ? INT32_MAX : bps));
    clear_exception(env);
}

static jbyteArray to_bytes(JNIEnv *env, const uint8_t *data, size_t len)
{
    jbyteArray out = (*env)->NewByteArray(env, (jsize)len);
    if (out && len > 0) {
        (*env)->SetByteArrayRegion(env, out, 0, (jsize)len, (const jbyte *)data);
    }
    return out;
}

static void on_datachannel_open(void *ud, const char *label)
{
    bridge_t *b = (bridge_t *)ud;
    JNIEnv *env = callback_env();
    if (!env) {
        return;
    }
    const char *text = label ? label : "";
    jbyteArray bytes = to_bytes(env, (const uint8_t *)text, strlen(text));
    if (bytes) {
        (*env)->CallVoidMethod(env, b->owner, g_on_datachannel_open, bytes);
        (*env)->DeleteLocalRef(env, bytes);
    }
    clear_exception(env);
}

static void on_datachannel_message(void *ud, const uint8_t *data, size_t len)
{
    bridge_t *b = (bridge_t *)ud;
    if (!data || len == 0) {
        return;
    }
    JNIEnv *env = callback_env();
    if (!env) {
        return;
    }
    jbyteArray bytes = to_bytes(env, data, len);
    if (bytes) {
        (*env)->CallVoidMethod(env, b->owner, g_on_datachannel_message, bytes);
        (*env)->DeleteLocalRef(env, bytes);
    }
    clear_exception(env);
}

static bridge_t *from_handle(jlong handle) { return (bridge_t *)(intptr_t)handle; }

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved)
{
    (void)reserved;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }
    jclass cls = (*env)->FindClass(env, "com/tailremote/android/rtc/TailRtc");
    if (!cls) {
        return JNI_ERR;
    }
    g_on_connected = (*env)->GetMethodID(env, cls, "onNativeConnected", "()V");
    g_on_disconnected = (*env)->GetMethodID(env, cls, "onNativeDisconnected", "()V");
    g_on_request_keyframe = (*env)->GetMethodID(env, cls, "onNativeRequestKeyframe", "()V");
    g_on_target_bitrate = (*env)->GetMethodID(env, cls, "onNativeTargetBitrate", "(I)V");
    g_on_datachannel_open = (*env)->GetMethodID(env, cls, "onNativeDataChannelOpen", "([B)V");
    g_on_datachannel_message = (*env)->GetMethodID(env, cls, "onNativeDataChannelMessage", "([B)V");
    if (!g_on_connected || !g_on_disconnected || !g_on_request_keyframe || !g_on_target_bitrate ||
        !g_on_datachannel_open || !g_on_datachannel_message) {
        return JNI_ERR;
    }
    if (pthread_key_create(&g_env_key, detach_thread) != 0) {
        return JNI_ERR;
    }
    g_vm = vm;
    return JNI_VERSION_1_6;
}

JNIEXPORT jlong JNICALL
Java_com_tailremote_android_rtc_TailRtc_nativeCreate(JNIEnv *env, jobject thiz, jint min_bitrate,
                                                     jint max_bitrate, jint mtu)
{
    bridge_t *b = (bridge_t *)calloc(1, sizeof(*b));
    if (!b) {
        return 0;
    }
    b->owner = (*env)->NewGlobalRef(env, thiz);
    if (!b->owner) {
        free(b);
        return 0;
    }
    tailrtc_config_t cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.user_data = b;
    cfg.on_connected = on_connected;
    cfg.on_disconnected = on_disconnected;
    cfg.on_request_keyframe = on_request_keyframe;
    cfg.on_target_bitrate = on_target_bitrate;
    cfg.on_datachannel_open = on_datachannel_open;
    cfg.on_datachannel_message = on_datachannel_message;
    cfg.min_bitrate_bps = (uint32_t)min_bitrate;
    cfg.max_bitrate_bps = (uint32_t)max_bitrate;
    cfg.mtu = (uint16_t)mtu;
    cfg.tailscale_only = 0;
    b->rtc = tailrtc_create(&cfg);
    if (!b->rtc) {
        (*env)->DeleteGlobalRef(env, b->owner);
        free(b);
        return 0;
    }
    return (jlong)(intptr_t)b;
}

JNIEXPORT void JNICALL
Java_com_tailremote_android_rtc_TailRtc_nativeDestroy(JNIEnv *env, jobject thiz, jlong handle)
{
    (void)thiz;
    bridge_t *b = from_handle(handle);
    if (!b) {
        return;
    }
    /* Joins the I/O thread, so no callback can run once this returns. */
    tailrtc_destroy(b->rtc);
    (*env)->DeleteGlobalRef(env, b->owner);
    free(b);
}

JNIEXPORT void JNICALL
Java_com_tailremote_android_rtc_TailRtc_nativeConfigure(JNIEnv *env, jobject thiz, jlong handle,
                                                        jstring codec, jboolean tailscale_only)
{
    (void)thiz;
    bridge_t *b = from_handle(handle);
    if (!b) {
        return;
    }
    const char *name = codec ? (*env)->GetStringUTFChars(env, codec, NULL) : NULL;
    tailrtc_set_preferred_codec(b->rtc, name);
    if (name) {
        (*env)->ReleaseStringUTFChars(env, codec, name);
    }
    tailrtc_set_tailscale_only(b->rtc, tailscale_only ? 1 : 0);
}

JNIEXPORT void JNICALL
Java_com_tailremote_android_rtc_TailRtc_nativeSetBitrateLimits(JNIEnv *env, jobject thiz, jlong handle,
                                                               jint min_bps, jint max_bps)
{
    (void)env;
    (void)thiz;
    bridge_t *b = from_handle(handle);
    if (b) {
        tailrtc_set_bitrate_limits(b->rtc, (uint32_t)min_bps, (uint32_t)max_bps);
    }
}

/* Returns the SDP answer, or null with *rc stored in result[0] on failure. */
JNIEXPORT jstring JNICALL
Java_com_tailremote_android_rtc_TailRtc_nativeOffer(JNIEnv *env, jobject thiz, jlong handle,
                                                    jstring offer, jstring host_ip,
                                                    jboolean renegotiate, jintArray result)
{
    (void)thiz;
    bridge_t *b = from_handle(handle);
    if (!b || !offer || !host_ip) {
        return NULL;
    }
    char *answer = (char *)calloc(1, ANSWER_CAP);
    if (!answer) {
        return NULL;
    }
    const char *sdp = (*env)->GetStringUTFChars(env, offer, NULL);
    const char *ip = (*env)->GetStringUTFChars(env, host_ip, NULL);
    int rc = -1;
    if (sdp && ip) {
        const char *ips[1] = {ip};
        rc = renegotiate ? tailrtc_renegotiate_offer(b->rtc, sdp, ips, 1, answer, ANSWER_CAP)
                         : tailrtc_handle_offer(b->rtc, sdp, ips, 1, answer, ANSWER_CAP);
    }
    if (sdp) {
        (*env)->ReleaseStringUTFChars(env, offer, sdp);
    }
    if (ip) {
        (*env)->ReleaseStringUTFChars(env, host_ip, ip);
    }
    jint code = (jint)rc;
    if (result) {
        (*env)->SetIntArrayRegion(env, result, 0, 1, &code);
    }
    jstring out = rc == 0 ? (*env)->NewStringUTF(env, answer) : NULL;
    free(answer);
    return out;
}

JNIEXPORT jint JNICALL
Java_com_tailremote_android_rtc_TailRtc_nativeSendVideo(JNIEnv *env, jobject thiz, jlong handle,
                                                        jobject buffer, jint offset, jint length,
                                                        jint rtp_ts, jboolean keyframe, jboolean hevc)
{
    (void)thiz;
    bridge_t *b = from_handle(handle);
    if (!b || !buffer || length <= 0 || offset < 0) {
        return -1;
    }
    const uint8_t *base = (const uint8_t *)(*env)->GetDirectBufferAddress(env, buffer);
    jlong cap = (*env)->GetDirectBufferCapacity(env, buffer);
    if (!base || (jlong)offset + (jlong)length > cap) {
        return -1;
    }
    tailrtc_video_frame_t frame;
    memset(&frame, 0, sizeof(frame));
    frame.codec = hevc ? TAILRTC_CODEC_H265 : TAILRTC_CODEC_H264;
    frame.data = base + offset;
    frame.len = (size_t)length;
    frame.is_avcc = 0; /* MediaCodec emits Annex B with in-band parameter sets */
    frame.rtp_timestamp_90khz = (uint32_t)rtp_ts;
    frame.is_keyframe = keyframe ? 1 : 0;
    return (jint)tailrtc_send_video_frame_ex(b->rtc, &frame);
}

JNIEXPORT jint JNICALL
Java_com_tailremote_android_rtc_TailRtc_nativeSendAudio(JNIEnv *env, jobject thiz, jlong handle,
                                                        jobject buffer, jint offset, jint length,
                                                        jint rtp_ts)
{
    (void)thiz;
    bridge_t *b = from_handle(handle);
    if (!b || !buffer || length <= 0 || offset < 0) {
        return -1;
    }
    const uint8_t *base = (const uint8_t *)(*env)->GetDirectBufferAddress(env, buffer);
    jlong cap = (*env)->GetDirectBufferCapacity(env, buffer);
    if (!base || (jlong)offset + (jlong)length > cap) {
        return -1;
    }
    return (jint)tailrtc_send_audio_packet(b->rtc, base + offset, (size_t)length, (uint32_t)rtp_ts);
}

JNIEXPORT jint JNICALL
Java_com_tailremote_android_rtc_TailRtc_nativeSendMessage(JNIEnv *env, jobject thiz, jlong handle,
                                                          jbyteArray utf8)
{
    (void)thiz;
    bridge_t *b = from_handle(handle);
    if (!b || !utf8) {
        return -1;
    }
    jsize len = (*env)->GetArrayLength(env, utf8);
    jbyte *bytes = (*env)->GetByteArrayElements(env, utf8, NULL);
    if (!bytes) {
        return -1;
    }
    int rc = tailrtc_send_datachannel(b->rtc, (const char *)bytes, (size_t)len);
    (*env)->ReleaseByteArrayElements(env, utf8, bytes, JNI_ABORT);
    return (jint)rc;
}

/*
 * out[0]=connected out[1]=ice_connected out[2]=negotiated_codec out[3]=audio_enabled
 * out[4]=audio_stereo out[5]=target_bitrate_bps out[6]=datachannel_open out[7]=frames_sent
 * Returns the negotiated H.264 profile-level-id (may be empty).
 */
JNIEXPORT jstring JNICALL
Java_com_tailremote_android_rtc_TailRtc_nativeStats(JNIEnv *env, jobject thiz, jlong handle,
                                                    jlongArray out)
{
    (void)thiz;
    bridge_t *b = from_handle(handle);
    if (!b || !out || (*env)->GetArrayLength(env, out) < 8) {
        return NULL;
    }
    tailrtc_stats_t st;
    memset(&st, 0, sizeof(st));
    tailrtc_get_stats(b->rtc, &st);
    jlong values[8] = {
        st.connected, st.ice_connected, (jlong)st.negotiated_codec, st.audio_enabled,
        st.audio_stereo, (jlong)st.target_bitrate_bps, st.datachannel_open, (jlong)st.frames_sent,
    };
    (*env)->SetLongArrayRegion(env, out, 0, 8, values);
    st.negotiated_profile_level_id[sizeof(st.negotiated_profile_level_id) - 1] = '\0';
    return (*env)->NewStringUTF(env, st.negotiated_profile_level_id);
}
