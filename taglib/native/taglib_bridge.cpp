#include "taglib_bridge.h"

#include <cstdlib>
#include <map>
#include <memory>
#include <vector>
#include <cstring>
#include <limits>
#include <optional>
#include <stdexcept>
#include <string>
#include <utility>

#include "audioproperties.h"
#include "fileref.h"
#include "tag.h"
#include "toolkit/tbytevectorstream.h"
#include "toolkit/tfilestream.h"
#include "toolkit/tpropertymap.h"
#include "toolkit/tvariant.h"
#include "mpeg/mpegfile.h"
#include "flac/flacproperties.h"
#include "riff/wav/wavproperties.h"
#include "riff/wav/wavfile.h"
#include "riff/aiff/aiffproperties.h"
#include "mp4/mp4properties.h"
#include "ape/apeproperties.h"
#include "asf/asfproperties.h"
#include "wavpack/wavpackproperties.h"
#include "trueaudio/trueaudioproperties.h"
#include "dsf/dsfproperties.h"
#include "dsdiff/dsdiffproperties.h"
#include "shorten/shortenproperties.h"
#include "shorten/shortenfile.h"
#include "matroska/matroskaproperties.h"

#ifdef _WIN32
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#endif

static_assert(TAGLIB_MAJOR_VERSION == 2 && TAGLIB_MINOR_VERSION == 3 && TAGLIB_PATCH_VERSION == 2,
              "Star Music requires official TagLib 2.3.2");

namespace {

/** 写入结果码与 Kotlin 侧 TagLibWriteResult 一一对应，绝不把失败报告成成功。
 *  Write status codes map one-to-one to Kotlin's TagLibWriteResult; a failure is never reported as success. */
constexpr int kWriteStatusOk = 0;
constexpr int kWriteStatusInvalid = 1;
constexpr int kWriteStatusUnsupported = 2;
constexpr int kWriteStatusFailure = 3;

/** 仅搬运 Kotlin 的写入补丁；nullopt 表示不修改，空字符串表示清除字段。
 *  Only transports Kotlin's write patch; nullopt means unchanged, an empty string clears the field. */
struct WritePatch
{
    std::optional<std::string> title;
    std::optional<std::string> artist;
    std::optional<std::string> album;
    std::optional<std::string> genre;
    std::optional<std::string> lyrics;
    std::optional<std::string> coverBase64;
    std::optional<std::string> coverMime;

    bool empty() const
    {
        return !title && !artist && !album && !genre && !lyrics && !coverBase64;
    }
};

#ifdef _WIN32
/** Windows 路径必须保留完整 Unicode，不能走本地 ANSI 代码页。 / Windows paths must preserve Unicode instead of using the local ANSI code page. */
std::wstring wide_path(const char *value)
{
    const int size = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, value, -1, nullptr, 0);
    if(size == 0)
        throw std::invalid_argument("Invalid UTF-8 path");
    std::wstring result(static_cast<size_t>(size), L'\0');
    if(MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, value, -1, result.data(), size) == 0)
        throw std::invalid_argument("Invalid UTF-8 path");
    result.pop_back();
    return result;
}
#endif

/** 文件名仅交给官方 FileRef 判断类型，不在桥中解析音频格式。 / The filename is only a hint to official FileRef; the bridge does not parse audio formats. */
class NamedMemoryStream final : public TagLib::ByteVectorStream
{
public:
    NamedMemoryStream(const char *name, const unsigned char *bytes, size_t length,
                      bool readOnly = true)
        : TagLib::ByteVectorStream(TagLib::ByteVector(reinterpret_cast<const char *>(bytes),
                                                     static_cast<unsigned int>(length))),
#ifdef _WIN32
          name_(wide_path(name)),
#else
          name_(name),
#endif
          readOnly_(readOnly)
    {
    }

    TagLib::FileName name() const override { return name_.c_str(); }
    bool readOnly() const override { return readOnly_; }

private:
#ifdef _WIN32
    std::wstring name_;
#else
    std::string name_;
#endif
    bool readOnly_;
};

std::string first_property(const TagLib::PropertyMap &properties, const char *key)
{
    const auto found = properties.find(key);
    if(found != properties.end()) {
        for(const auto &value : found->second) {
            if(!value.isEmpty())
                return value.to8Bit(true);
        }
    }
    return {};
}

std::string basic_text(const TagLib::PropertyMap &properties, const char *key,
                       const TagLib::String &basic)
{
    const auto value = first_property(properties, key);
    return value.empty() ? basic.to8Bit(true) : value;
}

/** 仅把 TagLib 已解码的字符串编码为 JSON。 / Serializes strings already decoded by TagLib as JSON. */
void append_string(std::string &json, const std::string &value)
{
    if(value.empty()) {
        json += "null";
        return;
    }
    static constexpr char hex[] = "0123456789abcdef";
    json += '"';
    for(const unsigned char byte : value) {
        switch(byte) {
        case '"': json += "\\\""; break;
        case '\\': json += "\\\\"; break;
        case '\b': json += "\\b"; break;
        case '\f': json += "\\f"; break;
        case '\n': json += "\\n"; break;
        case '\r': json += "\\r"; break;
        case '\t': json += "\\t"; break;
        default:
            if(byte < 0x20) {
                json += "\\u00";
                json += hex[byte >> 4];
                json += hex[byte & 0x0f];
            }
            else {
                json += static_cast<char>(byte);
            }
        }
    }
    json += '"';
}

void append_text_field(std::string &json, const char *key, const std::string &value)
{
    if(json.size() > 1)
        json += ',';
    json += '"';
    json += key;
    json += "\":";
    append_string(json, value);
}

void append_number_field(std::string &json, const char *key, int value)
{
    if(json.size() > 1)
        json += ',';
    json += '"';
    json += key;
    json += "\":";
    json += value > 0 ? std::to_string(value) : "null";
}

std::string base64(const TagLib::ByteVector &bytes)
{
    static constexpr char alphabet[] =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    std::string result;
    result.reserve((static_cast<size_t>(bytes.size()) + 2) / 3 * 4);
    for(size_t offset = 0; offset < bytes.size(); offset += 3) {
        const auto first = static_cast<unsigned char>(bytes[static_cast<unsigned int>(offset)]);
        const auto second = offset + 1 < bytes.size()
            ? static_cast<unsigned char>(bytes[static_cast<unsigned int>(offset + 1)]) : 0;
        const auto third = offset + 2 < bytes.size()
            ? static_cast<unsigned char>(bytes[static_cast<unsigned int>(offset + 2)]) : 0;
        result += alphabet[first >> 2];
        result += alphabet[((first & 3) << 4) | (second >> 4)];
        result += offset + 1 < bytes.size() ? alphabet[((second & 15) << 2) | (third >> 6)] : '=';
        result += offset + 2 < bytes.size() ? alphabet[third & 63] : '=';
    }
    return result;
}

int base64_value(char value)
{
    if(value >= 'A' && value <= 'Z') return value - 'A';
    if(value >= 'a' && value <= 'z') return value - 'a' + 26;
    if(value >= '0' && value <= '9') return value - '0' + 52;
    if(value == '+') return 62;
    if(value == '/') return 63;
    return -1;
}

/** 严格解码，供写入补丁中的封面字节使用；不解释任何媒体结构。 / Strict decode for patch artwork bytes; it interprets no media structure. */
bool decode_base64(const std::string &input, TagLib::ByteVector &output)
{
    std::string cleaned;
    cleaned.reserve(input.size());
    for(const char value : input) {
        if(value == ' ' || value == '\t' || value == '\r' || value == '\n')
            continue;
        cleaned += value;
    }
    if(cleaned.empty() || cleaned.size() % 4 != 0)
        return false;
    for(size_t index = 0; index < cleaned.size(); index += 4) {
        int values[4] = {0, 0, 0, 0};
        int padding = 0;
        for(int slot = 0; slot < 4; ++slot) {
            const char value = cleaned[index + static_cast<size_t>(slot)];
            if(value == '=') {
                // 填充只允许出现在最后一组的最后两个位置。 / Padding is only allowed in the last quad's final two slots.
                if(index + 4 != cleaned.size() || slot < 2)
                    return false;
                ++padding;
                values[slot] = 0;
            }
            else {
                if(padding > 0)
                    return false;
                values[slot] = base64_value(value);
                if(values[slot] < 0)
                    return false;
            }
        }
        output.append(static_cast<char>((values[0] << 2) | (values[1] >> 4)));
        if(padding < 2)
            output.append(static_cast<char>(((values[1] & 15) << 4) | (values[2] >> 2)));
        if(padding < 1)
            output.append(static_cast<char>(((values[2] & 3) << 6) | values[3]));
    }
    return !output.isEmpty();
}

char *allocated_copy(const std::string &value)
{
    auto result = static_cast<char *>(std::malloc(value.size() + 1));
    if(result)
        std::memcpy(result, value.c_str(), value.size() + 1);
    return result;
}

/** 生成 {\"status\":N,\"message\":...} 的独立错误 JSON。 / Builds an owned error JSON object. */
char *write_error(int status, const std::string &message)
{
    std::string json = "{\"status\":";
    json += std::to_string(status);
    json += ",\"message\":";
    append_string(json, message.empty() ? std::string("TagLib could not write this file") : message);
    json += '}';
    return allocated_copy(json);
}

/** 位深只通过官方具体 AudioProperties 访问；未公开的类型返回未知。 / Gets bit depth only from official concrete AudioProperties APIs; other types remain unknown. */
int bit_depth(const TagLib::AudioProperties *properties)
{
    if(const auto value = dynamic_cast<const TagLib::FLAC::Properties *>(properties)) return value->bitsPerSample();
    if(const auto value = dynamic_cast<const TagLib::RIFF::WAV::Properties *>(properties)) return value->bitsPerSample();
    if(const auto value = dynamic_cast<const TagLib::RIFF::AIFF::Properties *>(properties)) return value->bitsPerSample();
    if(const auto value = dynamic_cast<const TagLib::MP4::Properties *>(properties)) return value->bitsPerSample();
    if(const auto value = dynamic_cast<const TagLib::APE::Properties *>(properties)) return value->bitsPerSample();
    if(const auto value = dynamic_cast<const TagLib::ASF::Properties *>(properties)) return value->bitsPerSample();
    if(const auto value = dynamic_cast<const TagLib::WavPack::Properties *>(properties)) return value->bitsPerSample();
    if(const auto value = dynamic_cast<const TagLib::TrueAudio::Properties *>(properties)) return value->bitsPerSample();
    if(const auto value = dynamic_cast<const TagLib::DSF::Properties *>(properties)) return value->bitsPerSample();
    if(const auto value = dynamic_cast<const TagLib::DSDIFF::Properties *>(properties)) return value->bitsPerSample();
    if(const auto value = dynamic_cast<const TagLib::Shorten::Properties *>(properties)) return value->bitsPerSample();
    if(const auto value = dynamic_cast<const TagLib::Matroska::Properties *>(properties)) return value->bitsPerSample();
    return 0;
}

/** 序列化官方 TagLib 返回的标准化元信息，读写共用同一结构。 / Serializes normalized official TagLib metadata shared by read and write results. */
std::string metadata_json(TagLib::FileRef &reference)
{
    const auto properties = reference.properties();
    const auto tag = reference.tag();
    std::string json = "{";
    append_text_field(json, "title", basic_text(properties, "TITLE", tag ? tag->title() : TagLib::String()));
    append_text_field(json, "artist", basic_text(properties, "ARTIST", tag ? tag->artist() : TagLib::String()));
    append_text_field(json, "album", basic_text(properties, "ALBUM", tag ? tag->album() : TagLib::String()));
    append_text_field(json, "genre", basic_text(properties, "GENRE", tag ? tag->genre() : TagLib::String()));
    append_text_field(json, "lyrics", first_property(properties, "LYRICS"));
    auto encoder = first_property(properties, "ENCODING");
    if(encoder.empty()) encoder = first_property(properties, "ENCODER");
    if(encoder.empty()) encoder = first_property(properties, "ENCODEDBY");
    append_text_field(json, "encoder", encoder);

    const auto audio = reference.audioProperties();
    append_number_field(json, "durationMs", audio ? audio->lengthInMilliseconds() : 0);
    append_number_field(json, "bitrateKbps", audio ? audio->bitrate() : 0);
    append_number_field(json, "sampleRateHz", audio ? audio->sampleRate() : 0);
    append_number_field(json, "channels", audio ? audio->channels() : 0);
    append_number_field(json, "bitDepth", audio ? bit_depth(audio) : 0);

    TagLib::ByteVector cover;
    std::string cover_mime;
    bool selected = false;
    for(const auto &picture : reference.complexProperties("PICTURE")) {
        const auto data = picture.find("data");
        if(data == picture.end() || data->second.type() != TagLib::Variant::ByteVector)
            continue;
        const auto bytes = data->second.toByteVector();
        if(bytes.isEmpty())
            continue;
        const auto type = picture.find("pictureType");
        const bool front = type != picture.end() && type->second.toString() == "Front Cover";
        if(!selected || front) {
            cover = bytes;
            const auto mime = picture.find("mimeType");
            cover_mime = mime != picture.end() ? mime->second.toString().to8Bit(true) : std::string();
            selected = true;
            if(front)
                break;
        }
    }
    append_text_field(json, "coverBase64", base64(cover));
    append_text_field(json, "coverMime", cover_mime);
    json += '}';
    return json;
}

/** 返回独立分配的 JSON；FileRef 先销毁，借用的 stream 才离开调用方作用域。 / Returns independently allocated JSON; FileRef dies before the caller-owned stream leaves scope. */
char *read_stream(TagLib::IOStream &stream)
{
    if(!stream.isOpen() || stream.length() <= 0)
        return nullptr;
    TagLib::FileRef reference(&stream, true, TagLib::AudioProperties::Accurate);
    if(reference.isNull())
        return nullptr;

    // MPEG 的扩展名路径可能接受任意字节，使用官方内容检查确认。 / MPEG extension detection can accept arbitrary bytes; confirm with the official content check.
    if(dynamic_cast<TagLib::MPEG::File *>(reference.file())) {
        stream.seek(0);
        if(!TagLib::MPEG::File::isSupported(&stream))
            return nullptr;
    }

    // WAV 的扩展名构造也可能接受错误内容，仍只调用官方格式检查。
    // WAV's extension-based constructor can also accept invalid content; use only its official format check.
    if(dynamic_cast<TagLib::RIFF::WAV::File *>(reference.file())) {
        stream.seek(0);
        if(!TagLib::RIFF::WAV::File::isSupported(&stream))
            return nullptr;
    }

    return allocated_copy(metadata_json(reference));
}

//////////////////////////////////////////////////////////////////////////////
// 写入补丁解析：只处理 Kotlin 传输用的扁平 JSON 对象，不涉及任何音频格式。
// Write-patch parsing: only the flat JSON object transported by Kotlin, never audio formats.
//////////////////////////////////////////////////////////////////////////////

class PatchParser
{
public:
    explicit PatchParser(const char *text)
        : cursor_(text), end_(text + std::strlen(text))
    {
    }

    bool parse(WritePatch &patch, std::string &error)
    {
        skip_space();
        if(!consume('{')) return fail(error, "The write patch must be a JSON object");
        skip_space();
        if(consume('}')) return finish(error);
        while(true) {
            std::string key;
            skip_space();
            if(!parse_string(key, error)) return false;
            skip_space();
            if(!consume(':')) return fail(error, "The write patch field is missing ':'");
            skip_space();
            std::optional<std::string> value;
            if(consume_null()) {
                value = std::nullopt;
            }
            else {
                std::string text;
                if(!parse_string(text, error)) return false;
                value = std::move(text);
            }
            if(!assign(patch, key, value, error)) return false;
            skip_space();
            if(consume(',')) continue;
            if(consume('}')) return finish(error);
            return fail(error, "The write patch object is malformed");
        }
    }

private:
    static bool fail(std::string &error, const char *message)
    {
        error = message;
        return false;
    }

    bool finish(std::string &error)
    {
        skip_space();
        if(cursor_ != end_)
            return fail(error, "The write patch has trailing data");
        return true;
    }

    void skip_space()
    {
        while(cursor_ != end_ && (*cursor_ == ' ' || *cursor_ == '\t' ||
                                  *cursor_ == '\r' || *cursor_ == '\n'))
            ++cursor_;
    }

    bool consume(char expected)
    {
        if(cursor_ == end_ || *cursor_ != expected)
            return false;
        ++cursor_;
        return true;
    }

    bool consume_null()
    {
        if(end_ - cursor_ < 4 || std::strncmp(cursor_, "null", 4) != 0)
            return false;
        cursor_ += 4;
        return true;
    }

    static void append_utf8(std::string &out, unsigned int code)
    {
        if(code <= 0x7f) {
            out += static_cast<char>(code);
        }
        else if(code <= 0x7ff) {
            out += static_cast<char>(0xc0 | (code >> 6));
            out += static_cast<char>(0x80 | (code & 0x3f));
        }
        else if(code <= 0xffff) {
            out += static_cast<char>(0xe0 | (code >> 12));
            out += static_cast<char>(0x80 | ((code >> 6) & 0x3f));
            out += static_cast<char>(0x80 | (code & 0x3f));
        }
        else {
            out += static_cast<char>(0xf0 | (code >> 18));
            out += static_cast<char>(0x80 | ((code >> 12) & 0x3f));
            out += static_cast<char>(0x80 | ((code >> 6) & 0x3f));
            out += static_cast<char>(0x80 | (code & 0x3f));
        }
    }

    bool parse_hex4(unsigned int &value)
    {
        if(end_ - cursor_ < 4)
            return false;
        value = 0;
        for(int index = 0; index < 4; ++index) {
            const char digit = cursor_[index];
            int parsed = -1;
            if(digit >= '0' && digit <= '9') parsed = digit - '0';
            else if(digit >= 'a' && digit <= 'f') parsed = digit - 'a' + 10;
            else if(digit >= 'A' && digit <= 'F') parsed = digit - 'A' + 10;
            if(parsed < 0)
                return false;
            value = (value << 4) | static_cast<unsigned int>(parsed);
        }
        cursor_ += 4;
        return true;
    }

    bool parse_string(std::string &out, std::string &error)
    {
        if(!consume('"'))
            return fail(error, "Expected a JSON string in the write patch");
        out.clear();
        while(cursor_ != end_) {
            const auto value = static_cast<unsigned char>(*cursor_++);
            if(value == '"')
                return true;
            if(value != '\\') {
                out += static_cast<char>(value);
                continue;
            }
            if(cursor_ == end_)
                return fail(error, "The write patch string is truncated");
            switch(*cursor_++) {
            case '"': out += '"'; break;
            case '\\': out += '\\'; break;
            case '/': out += '/'; break;
            case 'b': out += '\b'; break;
            case 'f': out += '\f'; break;
            case 'n': out += '\n'; break;
            case 'r': out += '\r'; break;
            case 't': out += '\t'; break;
            case 'u': {
                unsigned int code = 0;
                if(!parse_hex4(code))
                    return fail(error, "The write patch has an invalid \\u escape");
                if(code >= 0xd800 && code <= 0xdbff) {
                    if(end_ - cursor_ < 6 || cursor_[0] != '\\' || cursor_[1] != 'u')
                        return fail(error, "The write patch has an unpaired UTF-16 surrogate");
                    cursor_ += 2;
                    unsigned int low = 0;
                    if(!parse_hex4(low) || low < 0xdc00 || low > 0xdfff)
                        return fail(error, "The write patch has an unpaired UTF-16 surrogate");
                    code = 0x10000 + ((code - 0xd800) << 10) + (low - 0xdc00);
                }
                else if(code >= 0xdc00 && code <= 0xdfff) {
                    return fail(error, "The write patch has an unpaired UTF-16 surrogate");
                }
                append_utf8(out, code);
                break;
            }
            default:
                return fail(error, "The write patch has an invalid escape sequence");
            }
        }
        return fail(error, "The write patch string is unterminated");
    }

    static bool assign(WritePatch &patch, const std::string &key,
                       std::optional<std::string> &value, std::string &error)
    {
        if(key == "title") patch.title = std::move(value);
        else if(key == "artist") patch.artist = std::move(value);
        else if(key == "album") patch.album = std::move(value);
        else if(key == "genre") patch.genre = std::move(value);
        else if(key == "lyrics") patch.lyrics = std::move(value);
        else if(key == "coverBase64") patch.coverBase64 = std::move(value);
        else if(key == "coverMime") patch.coverMime = std::move(value);
        else return fail(error, "The write patch contains an unsupported field");
        return true;
    }

    const char *cursor_;
    const char *end_;
};

/**
 * 仅通过官方 TagLib 的 PropertyMap 设置文本字段，并立即回读确认该格式确实接受字段。
 * Sets text fields through official TagLib's PropertyMap only, then reads them back to confirm the format really accepted them.
 */
int apply_text_patch(TagLib::FileRef &reference, const WritePatch &patch, std::string &error)
{
    const std::pair<const char *, const std::optional<std::string> *> fields[] = {
        {"TITLE", &patch.title},
        {"ARTIST", &patch.artist},
        {"ALBUM", &patch.album},
        {"GENRE", &patch.genre},
        {"LYRICS", &patch.lyrics},
    };

    TagLib::PropertyMap properties = reference.properties();
    for(const auto &[key, value] : fields) {
        if(!*value)
            continue;
        if((**value).empty()) {
            properties.erase(key);
        }
        else if(!properties.replace(key, TagLib::StringList(
                     TagLib::String(**value, TagLib::String::UTF8)))) {
            error = std::string("TagLib rejected the property ") + key;
            return kWriteStatusInvalid;
        }
    }

    const TagLib::PropertyMap unsupported = reference.setProperties(properties);
    for(const auto &[key, value] : fields) {
        if(!*value)
            continue;
        if(unsupported.contains(key)) {
            error = std::string("This format cannot store the field ") + key;
            return kWriteStatusUnsupported;
        }
    }

    // 回读内存中的 tag，避免格式静默丢弃字段。 / Re-read the in-memory tag so a format cannot silently drop a field.
    const TagLib::PropertyMap applied = reference.properties();
    for(const auto &[key, value] : fields) {
        if(!*value)
            continue;
        if(first_property(applied, key) != **value) {
            error = std::string("TagLib did not persist the field ") + key + " for this format";
            return kWriteStatusUnsupported;
        }
    }
    return kWriteStatusOk;
}

/** 封面通过官方 complexProperties(PICTURE) 写入；不支持时明确失败而不是跳过。 / Artwork is written through official complexProperties(PICTURE); unsupported formats fail explicitly instead of being skipped. */
int apply_cover_patch(TagLib::FileRef &reference, const WritePatch &patch, std::string &error)
{
    if(!patch.coverBase64)
        return kWriteStatusOk;
    if(!patch.coverMime || patch.coverMime->empty()) {
        error = "coverBase64 requires coverMime";
        return kWriteStatusInvalid;
    }
    TagLib::ByteVector cover;
    if(!decode_base64(*patch.coverBase64, cover)) {
        error = "coverBase64 is not valid base64";
        return kWriteStatusInvalid;
    }

    TagLib::VariantMap picture;
    picture.insert("data", cover);
    picture.insert("mimeType", TagLib::String(*patch.coverMime, TagLib::String::UTF8));
    picture.insert("pictureType", TagLib::String("Front Cover"));
    picture.insert("description", TagLib::String());
    TagLib::List<TagLib::VariantMap> pictures;
    pictures.append(picture);

    if(!reference.setComplexProperties("PICTURE", pictures)) {
        error = "This format cannot store an embedded picture";
        return kWriteStatusUnsupported;
    }

    for(const auto &stored : reference.complexProperties("PICTURE")) {
        const auto data = stored.find("data");
        if(data != stored.end() && data->second.type() == TagLib::Variant::ByteVector &&
           data->second.toByteVector() == cover)
            return kWriteStatusOk;
    }
    error = "TagLib did not persist the embedded picture for this format";
    return kWriteStatusUnsupported;
}

/** 在磁盘/更新后字节上确认补丁真的生效；失败明确返回，不产生“成功但没写入”。 / Confirms the patch persisted on disk/updated bytes; failure is explicit instead of a fake success. */
bool verify_persisted(TagLib::FileRef &reference, const WritePatch &patch, std::string &error)
{
    if(reference.isNull()) {
        error = "The saved file could not be reopened by TagLib for verification";
        return false;
    }
    const TagLib::PropertyMap properties = reference.properties();
    const std::pair<const char *, const std::optional<std::string> *> fields[] = {
        {"TITLE", &patch.title},
        {"ARTIST", &patch.artist},
        {"ALBUM", &patch.album},
        {"GENRE", &patch.genre},
        {"LYRICS", &patch.lyrics},
    };
    for(const auto &[key, value] : fields) {
        if(!*value)
            continue;
        if(first_property(properties, key) != **value) {
            error = std::string("The saved file does not contain the requested field ") + key;
            return false;
        }
    }
    if(patch.coverBase64) {
        TagLib::ByteVector cover;
        if(!decode_base64(*patch.coverBase64, cover)) {
            error = "coverBase64 is not valid base64";
            return false;
        }
        bool matched = false;
        for(const auto &stored : reference.complexProperties("PICTURE")) {
            const auto data = stored.find("data");
            if(data != stored.end() && data->second.type() == TagLib::Variant::ByteVector &&
               data->second.toByteVector() == cover) {
                matched = true;
                break;
            }
        }
        if(!matched) {
            error = "The saved file does not contain the requested embedded picture";
            return false;
        }
    }
    return true;
}

/** 补丁已应用到打开的 FileRef 后调用官方 save；不支持保存的格式明确归类。 / Calls official save after the patch is applied; formats without save support are classified explicitly. */
int save_reference(TagLib::FileRef &reference, std::string &error)
{
    if(!reference.file()) {
        error = "TagLib did not create a writable file handle for this input";
        return kWriteStatusFailure;
    }
    if(reference.file()->readOnly()) {
        error = "This file is read-only; TagLib cannot save tags without write access";
        return kWriteStatusFailure;
    }
    if(!reference.save()) {
        if(dynamic_cast<TagLib::Shorten::File *>(reference.file())) {
            error = "TagLib cannot save tags for the Shorten format";
            return kWriteStatusUnsupported;
        }
        error = "TagLib could not save the tags; the format may not be writable or the write failed";
        return kWriteStatusFailure;
    }
    return kWriteStatusOk;
}

/** 把文本/封面补丁应用到已打开的文件，成功时已调用官方 save。 / Applies text/artwork to an open file and calls official save on success. */
int apply_write_patch(TagLib::FileRef &reference, const WritePatch &patch, std::string &error)
{
    if(patch.empty())
        return kWriteStatusOk;
    int status = apply_text_patch(reference, patch, error);
    if(status == kWriteStatusOk)
        status = apply_cover_patch(reference, patch, error);
    if(status != kWriteStatusOk)
        return status;
    return save_reference(reference, error);
}

}

extern "C" const char *taglib_bridge_version(void)
{
    return "2.3.2";
}

extern "C" char *taglib_bridge_read_path(const char *utf8_path)
{
    if(!utf8_path || !*utf8_path)
        return nullptr;
    try {
#ifdef _WIN32
        const auto path = wide_path(utf8_path);
        TagLib::FileStream stream(path.c_str(), true);
#else
        TagLib::FileStream stream(utf8_path, true);
#endif
        return read_stream(stream);
    }
    catch(...) {
        return nullptr;
    }
}

extern "C" char *taglib_bridge_read_memory(const char *file_name,
                                        const unsigned char *bytes, size_t length)
{
    if(!bytes || length == 0 || length > std::numeric_limits<unsigned int>::max())
        return nullptr;
    try {
        NamedMemoryStream stream(file_name ? file_name : "", bytes, length);
        return read_stream(stream);
    }
    catch(...) {
        return nullptr;
    }
}

extern "C" char *taglib_bridge_write_path(const char *utf8_path, const char *utf8_json_patch)
{
    WritePatch patch;
    std::string error;
    if(!utf8_path || !*utf8_path)
        return write_error(kWriteStatusInvalid, "A UTF-8 path is required");
    if(!utf8_json_patch || !PatchParser(utf8_json_patch).parse(patch, error)) {
        if(error.empty())
            error = "A JSON write patch is required";
        return write_error(kWriteStatusInvalid, error);
    }
    try {
        {
#ifdef _WIN32
            const auto path = wide_path(utf8_path);
            TagLib::FileStream stream(path.c_str(), false);
#else
            TagLib::FileStream stream(utf8_path, false);
#endif
            if(!stream.isOpen())
                return write_error(kWriteStatusFailure, "TagLib could not open this file for writing");
            TagLib::FileRef reference(&stream, true, TagLib::AudioProperties::Accurate);
            if(reference.isNull())
                return write_error(kWriteStatusUnsupported, "TagLib does not support this container format");
            const int status = apply_write_patch(reference, patch, error);
            if(status != kWriteStatusOk)
                return write_error(status, error);
        }

#ifdef _WIN32
        const auto verify_path = wide_path(utf8_path);
        TagLib::FileStream verify_stream(verify_path.c_str(), true);
#else
        TagLib::FileStream verify_stream(utf8_path, true);
#endif
        if(!verify_stream.isOpen())
            return write_error(kWriteStatusFailure,
                               "The saved file could not be reopened for verification");
        TagLib::FileRef verify_reference(&verify_stream, true, TagLib::AudioProperties::Accurate);
        if(!verify_persisted(verify_reference, patch, error))
            return write_error(kWriteStatusFailure, error);

        std::string json = "{\"status\":0,\"metadata\":";
        json += metadata_json(verify_reference);
        json += '}';
        return allocated_copy(json);
    }
    catch(const std::exception &exception) {
        return write_error(kWriteStatusFailure, exception.what());
    }
    catch(...) {
        return write_error(kWriteStatusFailure, "TagLib write failed");
    }
}

extern "C" char *taglib_bridge_write_memory(const char *file_name,
                                         const unsigned char *bytes, size_t length,
                                         const char *utf8_json_patch)
{
    WritePatch patch;
    std::string error;
    if(!bytes || length == 0 || length > std::numeric_limits<unsigned int>::max())
        return write_error(kWriteStatusInvalid,
                           "The memory input must be non-empty and fit TagLib's buffer limits");
    if(!utf8_json_patch || !PatchParser(utf8_json_patch).parse(patch, error)) {
        if(error.empty())
            error = "A JSON write patch is required";
        return write_error(kWriteStatusInvalid, error);
    }
    try {
        const std::string name = file_name ? file_name : "";
        TagLib::ByteVector updated;
        {
            NamedMemoryStream stream(name.c_str(), bytes, length, false);
            TagLib::FileRef reference(&stream, true, TagLib::AudioProperties::Accurate);
            if(reference.isNull())
                return write_error(kWriteStatusUnsupported, "TagLib does not support this container format");
            const int status = apply_write_patch(reference, patch, error);
            if(status != kWriteStatusOk)
                return write_error(status, error);
            updated = *stream.data();
        }
        if(updated.isEmpty())
            return write_error(kWriteStatusFailure, "TagLib produced an empty file buffer");

        NamedMemoryStream verify_stream(name.c_str(),
                                        reinterpret_cast<const unsigned char *>(updated.data()),
                                        static_cast<size_t>(updated.size()), true);
        TagLib::FileRef verify_reference(&verify_stream, true, TagLib::AudioProperties::Accurate);
        if(!verify_persisted(verify_reference, patch, error))
            return write_error(kWriteStatusFailure, error);

        std::string json = "{\"status\":0,\"metadata\":";
        json += metadata_json(verify_reference);
        json += ",\"bytesBase64\":";
        append_string(json, base64(updated));
        json += '}';
        return allocated_copy(json);
    }
    catch(const std::exception &exception) {
        return write_error(kWriteStatusFailure, exception.what());
    }
    catch(...) {
        return write_error(kWriteStatusFailure, "TagLib write failed");
    }
}

extern "C" void taglib_bridge_free(char *value)
{
    std::free(value);
}

//////////////////////////////////////////////////////////////////////////////
// 句柄式 API 实现：只做类型转换，判断逻辑全部交给官方 TagLib。
// Handle API: pure type translation; all decisions stay inside official TagLib.
//////////////////////////////////////////////////////////////////////////////

struct taglib_bridge_tag
{
    TagLib::Tag *tag = nullptr;
    std::string title, artist, album, genre, comment;
};

struct taglib_bridge_audio
{
    TagLib::AudioProperties *audio = nullptr;
    int bitDepth = 0;
};

struct taglib_bridge_properties
{
    TagLib::PropertyMap map;
    std::map<std::string, std::string> cache;
    TagLib::ByteVector cover;
    std::string coverMime;
    bool coverResolved = false;
};

struct taglib_bridge_file
{
    std::unique_ptr<TagLib::FileRef> reference;
    std::unique_ptr<taglib_bridge_tag> tag;
    std::unique_ptr<taglib_bridge_audio> audio;
    std::unique_ptr<taglib_bridge_properties> properties;
};

namespace {

const char *owned(const std::string &value)
{
    return value.empty() ? nullptr : value.c_str();
}

std::string utf8_of(const TagLib::String &value)
{
    return value.isEmpty() ? std::string() : value.to8Bit(true);
}

/** 拒绝扩展名能过、内容不认的文件（MPEG/WAV 的构造器只按扩展名判断）。 */
bool content_supported(TagLib::FileRef &reference, TagLib::IOStream &stream)
{
    if(auto *mpeg = dynamic_cast<TagLib::MPEG::File *>(reference.file())) {
        (void)mpeg;
        stream.seek(0);
        return TagLib::MPEG::File::isSupported(&stream);
    }
    if(auto *wav = dynamic_cast<TagLib::RIFF::WAV::File *>(reference.file())) {
        (void)wav;
        stream.seek(0);
        return TagLib::RIFF::WAV::File::isSupported(&stream);
    }
    return true;
}

taglib_bridge_file *wrap(std::unique_ptr<TagLib::IOStream> stream)
{
    if(!stream || !stream->isOpen() || stream->length() <= 0)
        return nullptr;
    // 官方 2.3.2 的 FileRef 在 deleteStream=false 时不会计算 AudioProperties，
    // 所以把流的所有权交给 FileRef（它的析构负责释放），句柄只持有 FileRef。
    auto *raw = stream.release();
    auto file = std::make_unique<taglib_bridge_file>();
    file->reference = std::make_unique<TagLib::FileRef>(raw, true, TagLib::AudioProperties::Accurate);
    if(file->reference->isNull())
        return nullptr;
    if(!content_supported(*file->reference, *raw))
        return nullptr;
    return file.release();
}

} // namespace

extern "C" taglib_bridge_file *taglib_bridge_file_open_path(const char *utf8_path)
{
    if(!utf8_path || !*utf8_path)
        return nullptr;
    try {
#ifdef _WIN32
        const auto path = wide_path(utf8_path);
        return wrap(std::make_unique<TagLib::FileStream>(path.c_str(), true));
#else
        return wrap(std::make_unique<TagLib::FileStream>(utf8_path, true));
#endif
    }
    catch(...) {
        return nullptr;
    }
}

extern "C" taglib_bridge_file *taglib_bridge_file_open_memory(const char *file_name,
                                                        const unsigned char *bytes, size_t length)
{
    if(!bytes || length == 0 || length > std::numeric_limits<unsigned int>::max())
        return nullptr;
    try {
        return wrap(std::make_unique<NamedMemoryStream>(file_name ? file_name : "", bytes, length));
    }
    catch(...) {
        return nullptr;
    }
}

extern "C" taglib_bridge_tag *taglib_bridge_file_tag(taglib_bridge_file *file)
{
    if(!file || !file->reference)
        return nullptr;
    auto tag = file->reference->tag();
    if(!tag)
        return nullptr;
    if(!file->tag) {
        file->tag = std::make_unique<taglib_bridge_tag>();
        file->tag->tag = tag;
        file->tag->title = utf8_of(tag->title());
        file->tag->artist = utf8_of(tag->artist());
        file->tag->album = utf8_of(tag->album());
        file->tag->genre = utf8_of(tag->genre());
        file->tag->comment = utf8_of(tag->comment());
    }
    return file->tag.get();
}

extern "C" taglib_bridge_audio *taglib_bridge_file_audio(taglib_bridge_file *file)
{
    if(!file || !file->reference)
        return nullptr;
    auto audio = file->reference->audioProperties();
    if(!audio)
        return nullptr;
    if(!file->audio) {
        file->audio = std::make_unique<taglib_bridge_audio>();
        file->audio->audio = audio;
        file->audio->bitDepth = bit_depth(audio);
    }
    return file->audio.get();
}

extern "C" taglib_bridge_properties *taglib_bridge_file_properties(taglib_bridge_file *file)
{
    if(!file || !file->reference)
        return nullptr;
    if(!file->properties) {
        file->properties = std::make_unique<taglib_bridge_properties>();
        file->properties->map = file->reference->properties();
    }
    return file->properties.get();
}

extern "C" const char *taglib_bridge_tag_title(taglib_bridge_tag *tag)
{
    return tag ? owned(tag->title) : nullptr;
}

extern "C" const char *taglib_bridge_tag_artist(taglib_bridge_tag *tag)
{
    return tag ? owned(tag->artist) : nullptr;
}

extern "C" const char *taglib_bridge_tag_album(taglib_bridge_tag *tag)
{
    return tag ? owned(tag->album) : nullptr;
}

extern "C" const char *taglib_bridge_tag_genre(taglib_bridge_tag *tag)
{
    return tag ? owned(tag->genre) : nullptr;
}

extern "C" const char *taglib_bridge_tag_comment(taglib_bridge_tag *tag)
{
    return tag ? owned(tag->comment) : nullptr;
}

extern "C" int taglib_bridge_tag_year(taglib_bridge_tag *tag)
{
    return tag && tag->tag ? tag->tag->year() : 0;
}

extern "C" int taglib_bridge_tag_track(taglib_bridge_tag *tag)
{
    return tag && tag->tag ? tag->tag->track() : 0;
}

extern "C" int taglib_bridge_audio_length_ms(taglib_bridge_audio *audio)
{
    return audio && audio->audio ? audio->audio->lengthInMilliseconds() : 0;
}

extern "C" int taglib_bridge_audio_bitrate(taglib_bridge_audio *audio)
{
    return audio && audio->audio ? audio->audio->bitrate() : 0;
}

extern "C" int taglib_bridge_audio_sample_rate(taglib_bridge_audio *audio)
{
    return audio && audio->audio ? audio->audio->sampleRate() : 0;
}

extern "C" int taglib_bridge_audio_channels(taglib_bridge_audio *audio)
{
    return audio && audio->audio ? audio->audio->channels() : 0;
}

extern "C" int taglib_bridge_audio_bit_depth(taglib_bridge_audio *audio)
{
    return audio ? audio->bitDepth : 0;
}

extern "C" const char *taglib_bridge_properties_text(taglib_bridge_properties *properties, const char *utf8_key)
{
    if(!properties || !utf8_key || !*utf8_key)
        return nullptr;
    const std::string key(utf8_key);
    if(const auto hit = properties->cache.find(key); hit != properties->cache.end())
        return owned(hit->second);
    const auto values = properties->map.value(TagLib::String(key, TagLib::String::UTF8));
    if(values.isEmpty())
        return nullptr;
    const auto stored = properties->cache.emplace(key, utf8_of(values.front()));
    return owned(stored.first->second);
}

extern "C" const unsigned char *taglib_bridge_file_cover(taglib_bridge_file *file,
                                                       size_t *out_length,
                                                       char *mime_out, size_t mime_size)
{
    if(!file || !file->reference)
        return nullptr;
    auto properties = taglib_bridge_file_properties(file);
    if(!properties)
        return nullptr;
    if(!properties->coverResolved) {
        properties->coverResolved = true;
        bool selected = false;
        for(const auto &picture : file->reference->complexProperties("PICTURE")) {
            const auto data = picture.find("data");
            if(data == picture.end() || data->second.type() != TagLib::Variant::ByteVector)
                continue;
            const auto bytes = data->second.toByteVector();
            if(bytes.isEmpty())
                continue;
            const auto type = picture.find("pictureType");
            const bool front = type != picture.end() && type->second.toString() == "Front Cover";
            if(!selected || front) {
                properties->cover = bytes;
                const auto mime = picture.find("mimeType");
                properties->coverMime = mime != picture.end() ? mime->second.toString().to8Bit(true) : std::string();
                selected = true;
                if(front)
                    break;
            }
        }
    }
    if(properties->cover.isEmpty())
        return nullptr;
    if(out_length)
        *out_length = properties->cover.size();
    if(mime_out && mime_size > 0) {
        const auto length = std::min(properties->coverMime.size(), mime_size - 1);
        std::memcpy(mime_out, properties->coverMime.data(), length);
        mime_out[length] = '\0';
    }
    return reinterpret_cast<const unsigned char *>(properties->cover.data());
}

extern "C" void taglib_bridge_file_free(taglib_bridge_file *file)
{
    delete file;
}
