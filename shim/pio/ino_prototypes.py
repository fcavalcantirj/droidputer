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


def _blank(m):
    return "".join(ch if ch == "\n" else " " for ch in m.group(0))


def mask_literals(contents):
    """Same text with every string / char literal (raw strings included) replaced by spaces, newlines kept."""
    out, pos = [], 0
    for m in _RAW.finditer(contents):
        out.append(_STR.sub(_blank, contents[pos:m.start()]))
        out.append(_blank(m))
        pos = m.end()
    out.append(_STR.sub(_blank, contents[pos:]))
    return "".join(out)


try:
    from platformio.builder.tools import pioino

    conv = pioino.InoToCPPConverter
    conv.PROTOTYPE_RE = re.compile(conv.PROTOTYPE_RE.pattern.replace(r"template\<", r"template\s*\<"), conv.PROTOTYPE_RE.flags)
    _stock_parse = conv._parse_prototypes

    def _parse_prototypes(self, contents):
        # match objects from the masked copy: their groups and offsets equal the real text outside literals
        return _stock_parse(self, mask_literals(contents))

    conv._parse_prototypes = _parse_prototypes
except Exception as e:  # never break a build over this patch
    print("droidputter: .ino prototype patch not applied: %s" % e)
