// Bounded member metadata shared by the staged RAR decoder and its fixtures.
#pragma once
#include <array>
#include <cstddef>
#include <cstdint>
#include <set>
#include <string>
#include <utility>

class BoundedMemberManifest {
public:
    using Digest = std::array<unsigned char, 32>;

    static constexpr size_t maxMembers = 1000;
    static constexpr size_t maxPath = 512;
    static constexpr size_t maxDepth = 16;
    static constexpr size_t maxWire = 256 * 1024;

    bool begin(const wchar_t *name, size_t capacity, size_t bytes) {
        // A name is only listed here and never opened. The parent parses it again and has the final say.
        // Backslashes from RAR metadata are treated as component separators.
        if (!pending_.empty() || paths_.size() == maxMembers) return false;
        if (capacity > 1 && name[1] == L':' && ((name[0] >= L'a' && name[0] <= L'z') || (name[0] >= L'A' && name[0] <= L'Z')))
            return false;
        std::string escaped, folded;
        size_t depth = 1, i = 0;
        uint32_t first = 0, last = 0;
        for (; i < capacity && name[i] != L'\0'; ++i) {
            const uint32_t c = name[i] == L'\\' ? '/' : static_cast<uint32_t>(name[i]);
            // No controls, lone surrogates or private-use stand-ins for bytes that the decoder could not read.
            if (i == maxPath || c < 0x20 || (c >= 0x7f && c <= 0x9f) || (c >= 0xd800 && c <= 0xf8ff) || c > 0x10ffff)
                return false;
            if (c == '/') {
                if (!validComponent(first, last) || ++depth > maxDepth) return false;
                first = last = 0;
            } else {
                if (!first) first = c;
                last = c;
            }
            append(escaped, folded, c);
        }
        if (i == capacity || !validComponent(first, last)) return false;
        for (size_t slash = folded.find('/'); slash != std::string::npos; slash = folded.find('/', slash + 1))
            if (paths_.count(folded.substr(0, slash))) return false;
        const std::string prefix = folded + '/';
        const auto child = paths_.lower_bound(prefix);
        if (paths_.count(folded) ||
            (child != paths_.end() && child->compare(0, prefix.size(), prefix) == 0)) return false;
        const std::string row = std::to_string(bytes) + ':' + escaped + ':';
        if (row.size() + Digest{}.size() * 2 + 1 > maxWire - wire_.size()) return false;
        paths_.insert(folded);
        pending_ = row;
        return true;
    }

    bool confirm(const Digest &digest) {
        if (pending_.empty()) return false;
        static const char hex[] = "0123456789abcdef";
        wire_ += pending_;
        for (unsigned char value : digest) {
            wire_ += hex[value >> 4];
            wire_ += hex[value & 15];
        }
        wire_ += '\n';
        pending_.clear();
        return true;
    }

    const std::string &wire() const { return wire_; }
    std::string takeWire() && { return std::move(wire_); }

private:
    static bool validComponent(uint32_t first, uint32_t last) {
        // Covers the empty component, '.', '..', and trailing-dot aliases.
        return first && first != ' ' && last != ' ' && last != '.';
    }

    /** The wire is plain ASCII: every other UTF-8 byte, and '%' itself, is written as %XX. */
    static void append(std::string &escaped, std::string &folded, uint32_t c) {
        static const char hex[] = "0123456789ABCDEF";
        unsigned char utf8[4];
        size_t count = 0;
        if (c < 0x80) utf8[count++] = static_cast<unsigned char>(c);
        else if (c < 0x800) {
            utf8[count++] = static_cast<unsigned char>(0xc0 | (c >> 6));
            utf8[count++] = static_cast<unsigned char>(0x80 | (c & 63));
        } else if (c < 0x10000) {
            utf8[count++] = static_cast<unsigned char>(0xe0 | (c >> 12));
            utf8[count++] = static_cast<unsigned char>(0x80 | ((c >> 6) & 63));
            utf8[count++] = static_cast<unsigned char>(0x80 | (c & 63));
        } else {
            utf8[count++] = static_cast<unsigned char>(0xf0 | (c >> 18));
            utf8[count++] = static_cast<unsigned char>(0x80 | ((c >> 12) & 63));
            utf8[count++] = static_cast<unsigned char>(0x80 | ((c >> 6) & 63));
            utf8[count++] = static_cast<unsigned char>(0x80 | (c & 63));
        }
        for (size_t i = 0; i < count; ++i) {
            const unsigned char b = utf8[i];
            const bool plain = (b >= 'a' && b <= 'z') || (b >= 'A' && b <= 'Z') || (b >= '0' && b <= '9') ||
                b == '_' || b == '-' || b == '.' || b == '/' || b == ' ' || b == ',' || b == '(' || b == ')';
            if (plain) escaped += static_cast<char>(b);
            else { escaped += '%'; escaped += hex[b >> 4]; escaped += hex[b & 15]; }
            folded += static_cast<char>(b >= 'A' && b <= 'Z' ? b + ('a' - 'A') : b);
        }
    }

    std::set<std::string> paths_;
    std::string pending_;
    std::string wire_;
};
