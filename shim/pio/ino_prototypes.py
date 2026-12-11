# PlatformIO pre-script (extra_scripts = pre:...), set by tools/overlay.py for every overlay build. It lives under
# shim/ so the proxy's build key (content of shim/ + tools/overlay.py) changes whenever it does.
#
# PlatformIO turns an Arduino sketch (.ino) into C++ with a regex prototype generator
# (platformio/builder/tools/pioino.py, InoToCPPConverter). The Arduino IDE uses ctags instead, so two sketch shapes
# that build in the IDE fail under PlatformIO (measured 2026-12-11 on PlatformIO Core 6.2.0):
#   1. The regex also matches lines INSIDE string literals: an embedded web page's JavaScript "function x() {" became a
#      C++ prototype "function x();" -> "'function' does not name a type" (Evil-M5Project: 16 such prototypes).
#   2. "template <typename T>" with a space after "template" is not matched, so the template gets no prototype and an
#      earlier call is "not declared in this scope" (BadCard).
# This patches the converter in place: prototypes are matched on a copy of the sketch whose string and character
# literals are blanked (same length, newlines kept, so every offset still points into the real text), and the template
# prefix accepts whitespace. Build level only; the app's sources are never edited. If PlatformIO's converter ever
# changes shape, the patch steps aside with a warning and the stock behaviour stays.
import re

Import("env")  # noqa: F821  (SCons injects it)

_RAW = re.compile(r'(?:u8|u|U|L)?R"([^()\\\s]{0,16})\((.*?)\)\1"', re.S)
_STR = re.compile(r'"(?:\\.|[^"\\\n])*"|\'(?:\\.|[^\'\\\n])*\'')
_EXTERN_C = re.compile(r'\bextern\s+"C"')


def _blank(m):
    return "".join(ch if ch == "\n" else " " for ch in m.group(0))


def _blank_strings(text):
    # an `extern "C"` linkage spec is code, not a string: keep it so its prototype reads `extern "C" void f();`
    keep = [(m.start() + m.group(0).index('"'), m.end()) for m in _EXTERN_C.finditer(text)]
    return _STR.sub(lambda m: m.group(0) if any(a == m.start() for a, _ in keep) else _blank(m), text)


def mask_literals(contents):
    """Same text with every string / char literal (raw strings included) replaced by spaces, newlines kept."""
    out, pos = [], 0
    for m in _RAW.finditer(contents):
        out.append(_blank_strings(contents[pos:m.start()]))
        out.append(_blank(m))
        pos = m.end()
    out.append(_blank_strings(contents[pos:]))
    return "".join(out)


def _patch(conv):
    if getattr(conv, "_droidputter_patched", False):
        return False
    pat = conv.PROTOTYPE_RE.pattern
    # 'template <' with a space; an optional extern "C" linkage prefix; '::' and '<...>' in argument types
    # (`const std::vector<String>& v`, `ns::Type& t`), all of which ctags (the Arduino IDE) prototypes.
    pat = pat.replace(r"(?:template\<.*\>\s*)?", r'(?:template\s*\<.*\>\s*)?(?:extern\s+"C"\s+)?')
    pat = pat.replace(r"\([a-z_,\.\*\&\[\]\s\d]*\)", r"\([a-z_,\.\*\&\[\]\s\d:<>]*\)")
    if pat == conv.PROTOTYPE_RE.pattern:
        raise RuntimeError("PlatformIO's PROTOTYPE_RE changed shape; stock behaviour kept")
    conv.PROTOTYPE_RE = re.compile(pat, conv.PROTOTYPE_RE.flags)
    stock_parse = conv._parse_prototypes

    def _parse_prototypes(self, contents):
        # match objects from the masked copy: their groups and offsets equal the real text outside literals
        return stock_parse(self, mask_literals(contents))

    conv._parse_prototypes = _parse_prototypes
    conv._droidputter_patched = True
    return True


try:
    import sys

    # SCons loads PlatformIO's builder tools through its own loader, so the converter that runs is not necessarily
    # the one `import platformio.builder.tools.pioino` returns (2026-12-11: patching only that copy changed nothing
    # in CI). Patch every loaded module that defines it; import the package copy too in case none is loaded yet.
    from platformio.builder.tools import pioino  # noqa: F401

    patched = sum(
        _patch(m.InoToCPPConverter)
        for m in list(sys.modules.values())
        if m is not None and isinstance(getattr(m, "InoToCPPConverter", None), type)
    )
    print("droidputter: .ino prototype patch applied to %d converter class(es)" % patched)
except Exception as e:  # never break a build over this patch
    print("droidputter: .ino prototype patch not applied: %s" % e)
