"""Exercise native type declarations with a recording backend and no system policy."""
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class PolicyTypeTest(unittest.TestCase):
    def test_attribute_is_optional(self):
        source = (ROOT / "native/src/sepolicy/api.cpp").read_text()
        expand = source[source.index("template<typename F,"):
                        source.index("template<typename ...T>\nstatic inline void expand(const Xperms")]
        method = source[source.index("void SePolicy::type("):source.index("void SePolicy::attribute(")]
        harness = r"""
#include <concepts>
#include <string_view>
#include <utility>
#include <vector>
namespace rust { using Str = std::string_view; }
using Str = rust::Str;
using StrVec = std::vector<Str>;
constexpr int TYPE_TYPE = 0;
#define print_rule(...) ((void) 0)
struct Recorder {
    bool accept = true;
    int calls = 0;
    StrVec attributes;
    bool add_type(Str, int) { ++calls; return accept; }
    bool add_typeattribute(Str, Str attr) { attributes.push_back(attr); return true; }
};
struct SePolicy {
    Recorder *impl;
    void type(Str, StrVec) noexcept;
};
""" + expand + method + r"""
int main() {
    Recorder backend;
    SePolicy policy{&backend};
    policy.type("plain", {});
    if (backend.calls != 1 || !backend.attributes.empty()) return 1;
    policy.type("labeled", {"one", "two"});
    if (backend.attributes != StrVec{"one", "two"}) return 2;
    backend.accept = false;
    policy.type("rejected", {"other"});
    if (backend.attributes.size() != 2) return 3;
}
"""
        with tempfile.TemporaryDirectory() as directory:
            src = Path(directory) / "type.cpp"
            binary = src.with_suffix("")
            src.write_text(harness)
            subprocess.run(["c++", "-std=c++23", str(src), "-o", str(binary)], check=True)
            subprocess.run([str(binary)], check=True)


if __name__ == "__main__":
    unittest.main()
