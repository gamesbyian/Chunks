// Narrow metadata policy for the disposable staged RAR probe.
#pragma once
#include <array>
#include <cstddef>
#include <set>
#include <string>

class BoundedMemberManifest {
public:
    using Digest = std::array<unsigned char, 32>;

    bool begin(const wchar_t *name, size_t capacity, size_t bytes) {
        // The staged experiment admits a small printable ASCII repertoire.
        // Backslashes from RAR metadata are treated as component separators.
        if (!pending_.empty() || paths_.size() == 32) return false;
        std::string path, folded;
        size_t depth = 1, start = 0, i = 0;
        for (; i < capacity && name[i] != L'\0'; ++i) {
            wchar_t c = name[i] == L'\\' ? L'/' : name[i];
            if (i == 128 || !((c >= L'a' && c <= L'z') || (c >= L'A' && c <= L'Z') ||
                    (c >= L'0' && c <= L'9') || c == L'_' || c == L'-' || c == L'.' || c == L'/' ||
                    c == L' ' || c == L',' || c == L'(' || c == L')'))
                return false;
            if (c == L'/') {
                if (!validComponent(path, start) || ++depth > 8) return false;
                start = i + 1;
            }
            path += static_cast<char>(c);
            folded += static_cast<char>(c >= L'A' && c <= L'Z' ? c + (L'a' - L'A') : c);
        }
        if (i == capacity || !validComponent(path, start)) return false;
        for (size_t slash = folded.find('/'); slash != std::string::npos; slash = folded.find('/', slash + 1))
            if (paths_.count(folded.substr(0, slash))) return false;
        const std::string prefix = folded + '/';
        const auto child = paths_.lower_bound(prefix);
        if (paths_.count(folded) ||
            (child != paths_.end() && child->compare(0, prefix.size(), prefix) == 0)) return false;
        const std::string row = std::to_string(bytes) + ':' + path + ':';
        if (row.size() + Digest{}.size() * 2 + 1 > 4096 - wire_.size()) return false;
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

private:
    static bool validComponent(const std::string &path, size_t start) {
        // Covers the empty component, '.', '..', and trailing-dot aliases.
        return start < path.size() && path[start] != ' ' && path.back() != ' ' && path.back() != '.';
    }

    std::set<std::string> paths_;
    std::string pending_;
    std::string wire_;
};
