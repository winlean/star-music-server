#include "taglib_bridge.h"
#include <jni.h>
#include <cstring>
#include <memory>
#include <string>

namespace {
/** 用 Java 的 UTF-8 编码传输路径，避免 JNI modified UTF-8 损坏补充平面字符。 / Encode paths with Java UTF-8 so JNI modified UTF-8 cannot corrupt supplementary characters. */
std::string utf8(JNIEnv *env, jstring value) {
    if(!value) return {};
    const auto stringClass = env->GetObjectClass(value);
    const auto getBytes = env->GetMethodID(stringClass, "getBytes", "(Ljava/lang/String;)[B");
    const auto charset = env->NewStringUTF("UTF-8");
    const auto bytes = static_cast<jbyteArray>(env->CallObjectMethod(value, getBytes, charset));
    if(env->ExceptionCheck() || !bytes) return {};
    const auto length = env->GetArrayLength(bytes);
    std::string output(static_cast<std::size_t>(length), '\0');
    if(length > 0) env->GetByteArrayRegion(bytes, 0, length, reinterpret_cast<jbyte *>(output.data()));
    return output;
}

/** 把 C ABI 的 JSON 结果复制成字节数组并释放原生内存。 / Copies a C ABI JSON result into a byte array and frees the native memory. */
jbyteArray take_json(JNIEnv *env, char *raw) {
    const std::unique_ptr<char, decltype(&taglib_bridge_free)> json(raw, taglib_bridge_free);
    if(!json) return nullptr;
    const auto length = static_cast<jsize>(std::strlen(json.get()));
    auto output = env->NewByteArray(length);
    if(output) env->SetByteArrayRegion(output, 0, length, reinterpret_cast<const jbyte *>(json.get()));
    return output;
}
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_zxhhyj_taglib_NativeTagLibBindings_versionNative(JNIEnv *env, jclass) {
    return env->NewStringUTF(taglib_bridge_version());
}

/** JNI 只搬运输入与官方 TagLib 的结果；不读取或解释任何媒体结构。 / JNI only transports input and official TagLib results; it interprets no media structure. */
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_zxhhyj_taglib_NativeTagLibBindings_readNative(
    JNIEnv *env, jclass, jstring path, jstring fileName, jbyteArray bytes) {
    const auto name = utf8(env, fileName);
    const auto filePath = utf8(env, path);
    if(env->ExceptionCheck()) return nullptr;
    char *raw = nullptr;
    if(!filePath.empty()) {
        raw = taglib_bridge_read_path(filePath.c_str());
    }
    else if(bytes) {
        const auto length = env->GetArrayLength(bytes);
        auto *data = env->GetByteArrayElements(bytes, nullptr);
        if(!data) return nullptr;
        raw = taglib_bridge_read_memory(name.c_str(), reinterpret_cast<const unsigned char *>(data),
                                      static_cast<std::size_t>(length));
        env->ReleaseByteArrayElements(bytes, data, JNI_ABORT);
    }
    return take_json(env, raw);
}

/** 路径写入只转发 Kotlin 的补丁 JSON 与官方 TagLib 的结果。 / Path write only forwards Kotlin's patch JSON and official TagLib's result. */
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_zxhhyj_taglib_NativeTagLibBindings_writePathNative(
    JNIEnv *env, jclass, jstring path, jstring patchJson) {
    const auto filePath = utf8(env, path);
    const auto patch = utf8(env, patchJson);
    if(env->ExceptionCheck()) return nullptr;
    return take_json(env, taglib_bridge_write_path(filePath.c_str(), patch.c_str()));
}

/** 内存写入返回官方 TagLib 的结果 JSON（成功时含写入后的完整文件字节）。 / Memory write returns official TagLib's result JSON (with the updated file bytes on success). */
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_zxhhyj_taglib_NativeTagLibBindings_writeMemoryNative(
    JNIEnv *env, jclass, jstring fileName, jbyteArray bytes, jstring patchJson) {
    const auto name = utf8(env, fileName);
    const auto patch = utf8(env, patchJson);
    if(env->ExceptionCheck() || !bytes) return nullptr;
    const auto length = env->GetArrayLength(bytes);
    auto *data = env->GetByteArrayElements(bytes, nullptr);
    if(!data) return nullptr;
    const auto raw = taglib_bridge_write_memory(
        name.c_str(), reinterpret_cast<const unsigned char *>(data),
        static_cast<std::size_t>(length), patch.c_str());
    env->ReleaseByteArrayElements(bytes, data, JNI_ABORT);
    return take_json(env, raw);
}

//////////////////////////////////////////////////////////////////////////////
// 句柄式 JNI：一个 jlong 就是官方 TagLib 的 FileRef 句柄，字段按枚举取值，
// 避免为每个字段各写一份样板。 / Handle-style JNI: a jlong is the FileRef handle.
//////////////////////////////////////////////////////////////////////////////

extern "C" JNIEXPORT jlong JNICALL
Java_com_zxhhyj_taglib_NativeTagLibBindings_openPathHandleNative(
    JNIEnv *env, jclass, jstring path) {
    const auto filePath = utf8(env, path);
    if(env->ExceptionCheck() || filePath.empty()) return 0;
    return reinterpret_cast<jlong>(taglib_bridge_file_open_path(filePath.c_str()));
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_zxhhyj_taglib_NativeTagLibBindings_openMemoryHandleNative(
    JNIEnv *env, jclass, jstring fileName, jbyteArray bytes) {
    const auto name = utf8(env, fileName);
    if(env->ExceptionCheck() || !bytes) return 0;
    const auto length = env->GetArrayLength(bytes);
    auto *data = env->GetByteArrayElements(bytes, nullptr);
    if(!data) return 0;
    auto *file = taglib_bridge_file_open_memory(
        name.c_str(), reinterpret_cast<const unsigned char *>(data), static_cast<std::size_t>(length));
    env->ReleaseByteArrayElements(bytes, data, JNI_ABORT);
    return reinterpret_cast<jlong>(file);
}

namespace {
taglib_bridge_file *as_file(jlong handle)
{
    return reinterpret_cast<taglib_bridge_file *>(handle);
}
}

/** 0=title 1=artist 2=album 3=genre 4=comment；无值返回 null。 */
extern "C" JNIEXPORT jstring JNICALL
Java_com_zxhhyj_taglib_NativeTagLibBindings_tagTextNative(
    JNIEnv *env, jclass, jlong handle, jint field) {
    auto *file = as_file(handle);
    if(!file) return nullptr;
    auto *tag = taglib_bridge_file_tag(file);
    if(!tag) return nullptr;
    const char *value = nullptr;
    switch(field) {
    case 0: value = taglib_bridge_tag_title(tag); break;
    case 1: value = taglib_bridge_tag_artist(tag); break;
    case 2: value = taglib_bridge_tag_album(tag); break;
    case 3: value = taglib_bridge_tag_genre(tag); break;
    case 4: value = taglib_bridge_tag_comment(tag); break;
    default: break;
    }
    return value ? env->NewStringUTF(value) : nullptr;
}

/** 0=year 1=track。 */
extern "C" JNIEXPORT jint JNICALL
Java_com_zxhhyj_taglib_NativeTagLibBindings_tagIntNative(
    JNIEnv *env, jclass, jlong handle, jint field) {
    auto *file = as_file(handle);
    if(!file) return 0;
    auto *tag = taglib_bridge_file_tag(file);
    if(!tag) return 0;
    if(field == 0) return taglib_bridge_tag_year(tag);
    if(field == 1) return taglib_bridge_tag_track(tag);
    return 0;
}

/** 0=lengthMs 1=bitrate 2=sampleRate 3=channels 4=bitDepth。 */
extern "C" JNIEXPORT jint JNICALL
Java_com_zxhhyj_taglib_NativeTagLibBindings_audioIntNative(
    JNIEnv *env, jclass, jlong handle, jint field) {
    auto *file = as_file(handle);
    if(!file) return 0;
    auto *audio = taglib_bridge_file_audio(file);
    if(!audio) return 0;
    switch(field) {
    case 0: return taglib_bridge_audio_length_ms(audio);
    case 1: return taglib_bridge_audio_bitrate(audio);
    case 2: return taglib_bridge_audio_sample_rate(audio);
    case 3: return taglib_bridge_audio_channels(audio);
    case 4: return taglib_bridge_audio_bit_depth(audio);
    default: return 0;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_zxhhyj_taglib_NativeTagLibBindings_propertiesTextNative(
    JNIEnv *env, jclass, jlong handle, jstring key) {
    auto *file = as_file(handle);
    const auto name = utf8(env, key);
    if(!file || env->ExceptionCheck()) return nullptr;
    const char *value = taglib_bridge_properties_text(taglib_bridge_file_properties(file), name.c_str());
    return value ? env->NewStringUTF(value) : nullptr;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_zxhhyj_taglib_NativeTagLibBindings_coverNative(
    JNIEnv *env, jclass, jlong handle) {
    auto *file = as_file(handle);
    if(!file) return nullptr;
    size_t length = 0;
    const auto *bytes = taglib_bridge_file_cover(file, &length, nullptr, 0);
    if(!bytes || length == 0) return nullptr;
    auto output = env->NewByteArray(static_cast<jsize>(length));
    if(output) env->SetByteArrayRegion(output, 0, static_cast<jsize>(length),
                                       reinterpret_cast<const jbyte *>(bytes));
    return output;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_zxhhyj_taglib_NativeTagLibBindings_coverMimeNative(
    JNIEnv *env, jclass, jlong handle) {
    auto *file = as_file(handle);
    if(!file) return nullptr;
    char mime[128] = {0};
    const auto *bytes = taglib_bridge_file_cover(file, nullptr, mime, sizeof(mime));
    if(!bytes || !mime[0]) return nullptr;
    return env->NewStringUTF(mime);
}

extern "C" JNIEXPORT void JNICALL
Java_com_zxhhyj_taglib_NativeTagLibBindings_closeHandleNative(
    JNIEnv *, jclass, jlong handle) {
    taglib_bridge_file_free(as_file(handle));
}
