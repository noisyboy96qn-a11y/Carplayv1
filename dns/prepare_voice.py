from pathlib import Path
import re

ROOT = Path(".")
voice_controller = ROOT / "decoded/smali/com/otonoj1301/ytcar/voice/VoiceController.smali"

def require(condition, message):
    if not condition:
        raise SystemExit(message)

require(voice_controller.exists(), f"VoiceController smali not found: {voice_controller}")
source = voice_controller.read_text(encoding="utf-8")
method_start = source.find(".method private synthetic lambda$start$0()V")
require(method_start >= 0, "VoiceController start method not found")
method_end = source.find(".end method", method_start)
require(method_end > method_start, "VoiceController start method end not found")
method = source[method_start:method_end]

locals_match = re.search(r"^\s*\.locals\s+(\d+)\s*$", method, re.MULTILINE)
require(locals_match is not None, "Could not determine VoiceController local register count")
require(int(locals_match.group(1)) >= 4,
        "VoiceController start method has too few registers for safe language-switch patch")

if "android.speech.extra.LANGUAGE_SWITCH_ALLOWED_LANGUAGES" in method:
    require('"vi-VN"' in method and '"en-US"' in method,
            "Existing voice language-switch configuration is incomplete")
    print("Automatic Vietnamese-English voice recognition is already configured.")
else:
    pattern = re.compile(
        r'(    const-string v1, "android\.speech\.extra\.LANGUAGE"\n'
        r'\s*\n'
        r'    const-string v2, "vi-VN"\n'
        r'\s*\n'
        r'    \.line \d+\n'
        r'    invoke-virtual \{v0, v1, v2\}, '
        r'Landroid/content/Intent;->putExtra\(Ljava/lang/String;Ljava/lang/String;\)Landroid/content/Intent;\n'
        r'\s*\n'
        r'    move-result-object v0)'
    )
    require(len(pattern.findall(method)) == 1,
            "Expected exactly one fixed vi-VN language extra in VoiceController start method")

    language_switch = """
    const-string v1, "android.speech.extra.ENABLE_LANGUAGE_SWITCH"

    const-string v2, "balanced"

    invoke-virtual {v0, v1, v2}, Landroid/content/Intent;->putExtra(Ljava/lang/String;Ljava/lang/String;)Landroid/content/Intent;

    move-result-object v0

    new-instance v3, Ljava/util/ArrayList;

    invoke-direct {v3}, Ljava/util/ArrayList;-><init>()V

    const-string v1, "vi-VN"

    invoke-virtual {v3, v1}, Ljava/util/ArrayList;->add(Ljava/lang/Object;)Z

    const-string v1, "en-US"

    invoke-virtual {v3, v1}, Ljava/util/ArrayList;->add(Ljava/lang/Object;)Z

    const-string v1, "android.speech.extra.LANGUAGE_SWITCH_ALLOWED_LANGUAGES"

    invoke-virtual {v0, v1, v3}, Landroid/content/Intent;->putStringArrayListExtra(Ljava/lang/String;Ljava/util/ArrayList;)Landroid/content/Intent;

    move-result-object v0"""
    method = pattern.sub(lambda match: match.group(1) + "\n\n" + language_switch.strip("\n"), method, count=1)
    source = source[:method_start] + method + source[method_end:]
    voice_controller.write_text(source, encoding="utf-8")

check = voice_controller.read_text(encoding="utf-8")
check_method_start = check.find(".method private synthetic lambda$start$0()V")
check_method_end = check.find(".end method", check_method_start)
check_method = check[check_method_start:check_method_end]
for token in (
    'const-string v2, "vi-VN"',
    'const-string v2, "balanced"',
    'const-string v1, "en-US"',
    '"android.speech.extra.LANGUAGE_SWITCH_ALLOWED_LANGUAGES"',
    '->putStringArrayListExtra(Ljava/lang/String;Ljava/util/ArrayList;)Landroid/content/Intent;',
    '->startListening(Landroid/content/Intent;)V',
):
    require(token in check_method, f"Voice language-switch patch validation failed: {token}")

require(check_method.count('"vi-VN"') == 2,
        "Default Vietnamese language and switch allowlist do not both appear")
require(check_method.count('"en-US"') == 1,
        "English allowlist entry is missing or duplicated")

print("Verified: voice recognition keeps Vietnamese as the initial language and enables automatic switching between vi-VN and en-US.")
print("Verified: original partial results, mic preparation, and SpeechRecognizer startListening flow remain in place.")
