#ifndef STAR_TAGLIB_H
#define STAR_TAGLIB_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

/** 返回所链接的官方 TagLib 版本；无需释放。 / Returns the linked official TagLib version; do not free it. */
const char *taglib_bridge_version(void);

/** 只读打开 UTF-8 路径，返回需释放的 JSON；无效或不支持时返回 NULL。 / Opens a UTF-8 path read-only and returns owned JSON, or NULL for invalid/unsupported input. */
char *taglib_bridge_read_path(const char *utf8_path);

/** 用官方内存流读取字节与文件名提示；返回值用 taglib_bridge_free 释放。 / Reads bytes with a filename hint through an official memory stream; free the result with taglib_bridge_free. */
char *taglib_bridge_read_memory(const char *file_name, const unsigned char *bytes, size_t length);

/**
 * 用官方 FileRef + PropertyMap 写入 UTF-8 路径上的标签，返回需释放的结果 JSON。
 * Writes tags on a UTF-8 path through official FileRef + PropertyMap and returns owned result JSON.
 *
 * 补丁 JSON 字段：title/artist/album/genre/lyrics（字符串或 null）、coverBase64/coverMime（字符串或 null）。
 * 字符串为 null/缺省表示不修改，空字符串表示清除该字段；封面非空时用单张 Front Cover 替换全部内嵌图片。
 * Patch JSON fields: title/artist/album/genre/lyrics (string or null) and coverBase64/coverMime (string or null).
 * null/absent means unchanged, an empty string clears the field; a non-empty cover replaces all embedded pictures with one Front Cover.
 *
 * 结果 JSON：成功 {"status":0,"metadata":{...}}；失败 {"status":N,"message":"..."}，其中
 * 1=输入不合法，2=官方 TagLib 不支持该格式/能力，3=保存或校验失败。不会在失败时报告成功。
 * Result JSON: success {"status":0,"metadata":{...}}; failure {"status":N,"message":"..."} where
 * 1=invalid input, 2=official TagLib does not support the format/field, 3=save or verification failed. Failure never reports success.
 */
char *taglib_bridge_write_path(const char *utf8_path, const char *utf8_json_patch);

/**
 * 用官方内存流写入标签，成功结果额外含 bytesBase64（写入后的完整文件字节）。
 * Writes tags through an official memory stream; a successful result also carries bytesBase64 (the updated file bytes).
 * 其余语义与 taglib_bridge_write_path 相同。 / Other semantics match taglib_bridge_write_path.
 */
char *taglib_bridge_write_memory(const char *file_name, const unsigned char *bytes, size_t length,
                               const char *utf8_json_patch);

/** 释放读取/写入函数返回的 JSON；允许 NULL。 / Frees JSON returned by read/write functions; NULL is accepted. */
void taglib_bridge_free(char *value);

//////////////////////////////////////////////////////////////////////////////
// 句柄式 API：与官方 TagLib 的对象模型一一对应（FileRef / Tag / AudioProperties / PropertyMap）
// Handle API mirroring TagLib's own object model.
//
// 生命周期约定与上游一致：file 拥有 tag/audio/properties，**子句柄随 file 关闭失效**，
// 因此子句柄不需要单独释放；返回的字符串同样在 file 释放前有效。
// Lifetime matches upstream: the file owns tag/audio/properties, sub-handles die with the file,
// and returned strings stay valid until the file is freed.
//////////////////////////////////////////////////////////////////////////////

typedef struct taglib_bridge_file taglib_bridge_file;
typedef struct taglib_bridge_tag taglib_bridge_tag;
typedef struct taglib_bridge_audio taglib_bridge_audio;
typedef struct taglib_bridge_properties taglib_bridge_properties;

/** 打开 UTF-8 路径；失败返回 NULL。 / Opens a UTF-8 path; NULL on failure. */
taglib_bridge_file *taglib_bridge_file_open_path(const char *utf8_path);

/** 用官方内存流打开（文件名仅作格式提示）；失败返回 NULL。 */
taglib_bridge_file *taglib_bridge_file_open_memory(const char *file_name,
                                               const unsigned char *bytes, size_t length);

/** 对应 FileRef::tag()；文件无标签时返回 NULL。 */
taglib_bridge_tag *taglib_bridge_file_tag(taglib_bridge_file *file);

/** 对应 FileRef::audioProperties()；无音频属性时返回 NULL。 */
taglib_bridge_audio *taglib_bridge_file_audio(taglib_bridge_file *file);

/** 对应 FileRef::properties()（PropertyMap），恒非 NULL。 */
taglib_bridge_properties *taglib_bridge_file_properties(taglib_bridge_file *file);

/** Tag 字段；无值返回 NULL。 / Tag fields; NULL when unset. */
const char *taglib_bridge_tag_title(taglib_bridge_tag *tag);
const char *taglib_bridge_tag_artist(taglib_bridge_tag *tag);
const char *taglib_bridge_tag_album(taglib_bridge_tag *tag);
const char *taglib_bridge_tag_genre(taglib_bridge_tag *tag);
const char *taglib_bridge_tag_comment(taglib_bridge_tag *tag);
int taglib_bridge_tag_year(taglib_bridge_tag *tag);
int taglib_bridge_tag_track(taglib_bridge_tag *tag);

/** AudioProperties 字段；单位与上游一致（毫秒、kbps、Hz）。 */
int taglib_bridge_audio_length_ms(taglib_bridge_audio *audio);
int taglib_bridge_audio_bitrate(taglib_bridge_audio *audio);
int taglib_bridge_audio_sample_rate(taglib_bridge_audio *audio);
int taglib_bridge_audio_channels(taglib_bridge_audio *audio);
int taglib_bridge_audio_bit_depth(taglib_bridge_audio *audio);

/** PropertyMap：取某个键的第一条 UTF-8 值；不存在返回 NULL。 */
const char *taglib_bridge_properties_text(taglib_bridge_properties *properties, const char *utf8_key);

/**
 * 内嵌封面（Front Cover 优先），来自官方 FileRef::complexProperties("PICTURE")。
 * 返回文件拥有的字节，长度写入 out_length；MIME 以 NUL 结尾写入 mime_out。没有封面返回 NULL。
 */
const unsigned char *taglib_bridge_file_cover(taglib_bridge_file *file,
                                            size_t *out_length,
                                            char *mime_out, size_t mime_size);

/** 释放文件及其子句柄；允许 NULL。 */
void taglib_bridge_file_free(taglib_bridge_file *file);

#ifdef __cplusplus
}
#endif

#endif
