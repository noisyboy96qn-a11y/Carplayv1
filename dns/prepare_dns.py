from pathlib import Path
import os
import subprocess
import xml.etree.ElementTree as ET

ROOT = Path(".")
DECODED = ROOT / "decoded"
ANDROID_NS = "http://schemas.android.com/apk/res/android"
A = "{" + ANDROID_NS + "}"
ET.register_namespace("android", ANDROID_NS)

def require(condition, message):
    if not condition:
        raise SystemExit(message)

def has_id(node, name):
    return node.attrib.get(A + "id", "").endswith("/" + name)

# Add a Custom DNS settings entry without changing the original four retained settings.
layout_path = DECODED / "res/layout/phone_home.xml"
tree = ET.parse(layout_path)
layout_root = tree.getroot()
settings_panel = next((n for n in layout_root.iter() if has_id(n, "phone_settings_panel")), None)
require(settings_panel is not None, "phone_settings_panel not found")
settings_scroll = next((n for n in settings_panel.iter() if has_id(n, "phone_settings_scroll")), None)
require(settings_scroll is not None, "phone_settings_scroll not found")
content = list(settings_scroll)[0]

dns_row = next((n for n in content.iter() if has_id(n, "nextdns_settings_open")), None)
if dns_row is None:
    anchor = next((n for n in list(content)
                   if n.tag.endswith("TextView")
                   and n.attrib.get(A + "text") == "@string/video_quality_title"), None)
    require(anchor is not None, "Could not locate video-quality section for DNS entry")

    heading = ET.Element("TextView", {
        A + "text": "Custom DNS",
        "style": "@style/PhoneSectionTitle"
    })
    dns_row = ET.Element("LinearLayout", {
        A + "id": "@+id/nextdns_settings_open",
        A + "clickable": "true",
        A + "focusable": "true",
        A + "onClick": "openNextDnsSettings",
        A + "foreground": "?selectableItemBackground",
        A + "contentDescription": "Nhập địa chỉ NextDNS cho WebView của YTCar",
        "style": "@style/PhoneSettingsCard"
    })
    ET.SubElement(dns_row, "TextView", {
        A + "text": "NextDNS",
        "style": "@style/PhonePermissionTitle"
    })
    ET.SubElement(dns_row, "TextView", {
        A + "text": "Nhập hostname NextDNS để áp dụng cho YTCar",
        A + "layout_marginTop": "4.0dip",
        "style": "@style/PhoneLead"
    })
    position = list(content).index(anchor)
    content.insert(position, heading)
    content.insert(position + 1, dns_row)
else:
    heading = next((n for n in list(content)
                    if n.tag.endswith("TextView")
                    and n.attrib.get(A + "text") in ("DNS riêng", "Custom DNS")), None)
    if heading is not None:
        heading.set(A + "text", "Custom DNS")
    row_title = next((n for n in dns_row.iter()
                      if n.tag.endswith("TextView")
                      and n.attrib.get(A + "text", "").startswith("NextDNS")), None)
    if row_title is not None:
        row_title.set(A + "text", "NextDNS")

tree.write(layout_path, encoding="utf-8", xml_declaration=True)

# Register the Application early so proxy configuration is installed before WebView startup.
manifest_path = DECODED / "AndroidManifest.xml"
manifest_tree = ET.parse(manifest_path)
manifest = manifest_tree.getroot()
app = manifest.find("application")
require(app is not None, "Manifest application element not found")

application_name = "com.otonoj1301.ytcar.dns.DnsLifecycleApplication"
existing_application = app.attrib.get(A + "name")
require(existing_application in (None, application_name),
        "APK declares another Application subclass; cannot safely replace it")
app.set(A + "name", application_name)

def add_permission(name):
    if not any(n.tag == "uses-permission" and n.attrib.get(A + "name") == name for n in manifest):
        ET.SubElement(manifest, "uses-permission", {A + "name": name})

add_permission("android.permission.INTERNET")

activity_name = "com.otonoj1301.ytcar.dns.DnsSettingsActivity"
if not any(n.tag == "activity" and n.attrib.get(A + "name") == activity_name for n in app):
    ET.SubElement(app, "activity", {
        A + "name": activity_name,
        A + "exported": "false",
        A + "screenOrientation": "portrait",
        A + "theme": "@style/Theme.YTCar.Phone"
    })

manifest_tree.write(manifest_path, encoding="utf-8", xml_declaration=True)

# Connect the DNS row to its screen using the existing MainActivity XML onClick convention.
main_activity = DECODED / "smali/com/otonoj1301/ytcar/MainActivity.smali"
require(main_activity.exists(), "MainActivity smali file not found")
smali = main_activity.read_text(encoding="utf-8")
method_name = ".method public openNextDnsSettings(Landroid/view/View;)V"
if method_name not in smali:
    method = """
.method public openNextDnsSettings(Landroid/view/View;)V
    .locals 2

    new-instance v0, Landroid/content/Intent;
    const-class v1, Lcom/otonoj1301/ytcar/dns/DnsSettingsActivity;
    invoke-direct {v0, p0, v1}, Landroid/content/Intent;-><init>(Landroid/content/Context;Ljava/lang/Class;)V
    invoke-virtual {p0, v0}, Lcom/otonoj1301/ytcar/MainActivity;->startActivity(Landroid/content/Intent;)V
    return-void
.end method
"""
    require(smali.rstrip().endswith(".end method"),
            "MainActivity smali does not end at a method boundary")
    smali = smali.rstrip() + "\n\n" + method + "\n"
    main_activity.write_text(smali, encoding="utf-8")

# Compile the proxy and UI plus the AndroidX WebKit support library into a new DEX.
sdk = Path(os.environ["ANDROID_HOME"])
android_jar = sdk / "platforms/android-35/android.jar"
build_tools = sdk / "build-tools/36.0.0"
webkit_jar = ROOT / ".dns-deps/webkit-classes.jar"
annotation_jar = ROOT / ".dns-deps/annotation-jvm.jar"
require(android_jar.exists(), f"Android platform jar missing: {android_jar}")
require(webkit_jar.exists() and webkit_jar.stat().st_size > 10000,
        "AndroidX WebKit classes.jar missing or incomplete")
require(annotation_jar.exists() and annotation_jar.stat().st_size > 10000,
        "AndroidX annotation classes missing or incomplete")

# The pre-DNS YTCar APK already bundles AndroidX WebKit. Compile against the matching
# Maven API jar, but do not package a second copy of androidx.webkit into classes4.dex.
webkit_roots = sorted(DECODED.glob("smali*"))
require(any((root / "androidx/webkit/ProxyController.smali").exists() for root in webkit_roots),
        "Base APK does not contain AndroidX ProxyController")
require(any((root / "androidx/webkit/ProxyConfig$Builder.smali").exists() for root in webkit_roots),
        "Base APK does not contain AndroidX ProxyConfig.Builder")
builder_smali = next(root / "androidx/webkit/ProxyConfig$Builder.smali"
                     for root in webkit_roots
                     if (root / "androidx/webkit/ProxyConfig$Builder.smali").exists())
builder_source = builder_smali.read_text(encoding="utf-8", errors="replace")
require("removeImplicitRules" in builder_source,
        "Bundled WebKit ProxyConfig.Builder lacks removeImplicitRules()")
require("addDirect" in builder_source,
        "Bundled WebKit ProxyConfig.Builder lacks addDirect() fallback")

javac = Path(os.environ.get("JAVA_HOME", "")) / "bin/javac"
d8 = build_tools / "d8"
require(javac.exists(), "javac not found")
require(d8.exists(), f"d8 not found: {d8}")

out = ROOT / ".nextdns-build"
classes = out / "classes"
dex_dir = out / "dex"
classes.mkdir(parents=True, exist_ok=True)
dex_dir.mkdir(parents=True, exist_ok=True)

sources = [
    ROOT / "dns/DnsSettingsActivity.java",
    ROOT / "dns/DnsLifecycleApplication.java",
    ROOT / "dns/DnsProxyManager.java",
    ROOT / "dns/NextDnsHttpProxy.java",
]
for source in sources:
    require(source.exists(), f"Java source missing: {source}")

classpath = os.pathsep.join([str(android_jar), str(webkit_jar), str(annotation_jar)])
subprocess.run([
    str(javac), "-source", "8", "-target", "8",
    "-classpath", classpath,
    "-d", str(classes),
    *[str(source) for source in sources]
], check=True)

class_files = sorted(str(path) for path in classes.rglob("*.class"))
require(class_files, "No DNS proxy class files were generated")
subprocess.run([
    str(d8), "--min-api", "28", "--lib", str(android_jar),
    "--output", str(dex_dir),
    *class_files
], check=True)

generated_dex = dex_dir / "classes.dex"
require(generated_dex.exists(), "D8 did not generate classes.dex")
target_dex = DECODED / "classes4.dex"
require(not target_dex.exists(), "classes4.dex already exists; refusing to overwrite")
target_dex.write_bytes(generated_dex.read_bytes())

# Structural assertions: no VPN service or BIND_VPN_SERVICE permission is introduced.
check_layout = ET.parse(layout_path).getroot()
require(any(has_id(n, "nextdns_settings_open") for n in check_layout.iter()),
        "NextDNS settings row missing")
require(any(n.attrib.get(A + "text") == "Custom DNS"
            for n in check_layout.iter() if n.tag.endswith("TextView")),
        "Custom DNS settings heading missing")
require(not any(n.attrib.get(A + "text") == "NextDNS · không dùng VPN"
                for n in check_layout.iter() if n.tag.endswith("TextView")),
        "Obsolete no-VPN label remains in settings row")
check_manifest = ET.parse(manifest_path).getroot()
check_app = check_manifest.find("application")
require(check_app.attrib.get(A + "name") == application_name,
        "DNS Application class was not registered")
require(any(n.tag == "activity" and n.attrib.get(A + "name") == activity_name for n in check_app),
        "DNS settings Activity not registered")
for node in check_app:
    if node.tag == "service" and "DnsVpnService" in node.attrib.get(A + "name", ""):
        raise SystemExit("Legacy DnsVpnService must not be present in the no-VPN build")
for node in check_manifest.findall("uses-permission"):
    if node.attrib.get(A + "name") == "android.permission.BIND_VPN_SERVICE":
        raise SystemExit("BIND_VPN_SERVICE permission must not be present")

require(method_name in main_activity.read_text(encoding="utf-8"),
        "MainActivity DNS settings click handler missing")
require(target_dex.stat().st_size > 20000,
        "New DEX unexpectedly small; AndroidX WebKit may not have been packaged")

print("Custom DNS WebView proxy integration prepared:")
print("- DNS page uses a shared back/title toolbar and has no explanatory subtitle")
print("- Settings entry label is Custom DNS / NextDNS; no no-VPN suffix")
print("- Uses AndroidX ProxyController / PROXY_OVERRIDE")
print("- Local HTTP CONNECT proxy binds only to 127.0.0.1")
print("- DNS A/AAAA lookups use NextDNS DoH")
print("- No VpnService, VPN permission, or Android Private DNS modification")
print(f"- Generated DEX: {target_dex} ({target_dex.stat().st_size} bytes)")
