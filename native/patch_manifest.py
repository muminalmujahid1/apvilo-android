import re

path = "android/app/src/main/AndroidManifest.xml"
s = open(path, encoding="utf-8").read()

perms = ["QUERY_ALL_PACKAGES", "REQUEST_INSTALL_PACKAGES", "REQUEST_DELETE_PACKAGES",
         "POST_NOTIFICATIONS", "RECEIVE_BOOT_COMPLETED",
         "ACCESS_NETWORK_STATE", "UPDATE_PACKAGES_WITHOUT_USER_ACTION"]
add = "".join(
    '    <uses-permission android:name="android.permission.%s" />\n' % p
    for p in perms if p not in s
)
if add:
    s = s.replace("<application", add + "    <application", 1)

# Capacitor's template already declares this provider; add it only if missing
if "androidx.core.content.FileProvider" not in s:
    provider = (
        '\n        <provider android:name="androidx.core.content.FileProvider"'
        ' android:authorities="${applicationId}.fileprovider"'
        ' android:exported="false" android:grantUriPermissions="true">'
        '\n            <meta-data android:name="android.support.FILE_PROVIDER_PATHS"'
        ' android:resource="@xml/file_paths" />\n        </provider>\n'
    )
    s = re.sub(r"(<application[^>]*>)", lambda m: m.group(1) + provider, s, count=1)

# Background check for new versions (update notifications)
if "UpdateJob" not in s:
    service = (
        '    <service android:name="com.muminalmujahid.apvilo.AppManagerPlugin$UpdateJob"'
        ' android:permission="android.permission.BIND_JOB_SERVICE" android:exported="false" />\n'
    )
    receiver = (
        '    <receiver android:name="com.muminalmujahid.apvilo.AppManagerPlugin$InstallReceiver"'
        ' android:exported="false" />\n'
    )
    s = s.replace("</application>", service + receiver + "    </application>", 1)

open(path, "w", encoding="utf-8").write(s)
print(s)


# ---------- not debuggable ----------
# Still built with assembleDebug and signed with the same key, so updates keep working,
# but the finished app can no longer be inspected over USB
gradle_path = "android/app/build.gradle"
gradle_text = open(gradle_path, encoding="utf-8").read()
gradle_text, found = re.subn(r"buildTypes\s*\{", "buildTypes {\n        debug { debuggable false }",
                             gradle_text, count=1)
if not found:
    raise SystemExit("Could not find buildTypes in build.gradle")
open(gradle_path, "w", encoding="utf-8").write(gradle_text)
print("Debugging turned off")


# ---------- app icons and splash screen ----------
import os
import shutil
import subprocess
import sys

res = "android/app/src/main/res"
if os.path.isdir("native/res"):
    shutil.copytree("native/res", res, dirs_exist_ok=True)
    print("App icons copied")

# Splash: white background with the logo, same size as each splash.png the template made
try:
    try:
        from PIL import Image
    except ImportError:
        subprocess.check_call([sys.executable, "-m", "pip", "install", "--quiet", "pillow"])
        from PIL import Image
    logo = Image.open("native/logo.png").convert("RGB")
    count = 0
    for folder in os.listdir(res):
        target = os.path.join(res, folder, "splash.png")
        if folder.startswith("drawable") and os.path.isfile(target):
            w, h = Image.open(target).size
            side = int(min(w, h) * 0.5)
            canvas = Image.new("RGB", (w, h), "white")
            canvas.paste(logo.resize((side, side), Image.LANCZOS), ((w - side) // 2, (h - side) // 2))
            canvas.save(target)
            count += 1
    print("Splash screens updated:", count)
except Exception as error:
    print("Splash skipped:", error)


# ---------- version number ----------
# Each GitHub build gets a higher version, so APVILO can tell when it is outdated
run = os.environ.get("GITHUB_RUN_NUMBER", "")
if run.isdigit():
    gradle = "android/app/build.gradle"
    text = open(gradle, encoding="utf-8").read()
    text, a = re.subn(r"versionCode \d+", "versionCode " + run, text, count=1)
    text, b = re.subn(r'versionName "[^"]*"', 'versionName "1.0.%s"' % run, text, count=1)
    if not (a and b):
        sys.exit("Could not set the version in build.gradle")
    open(gradle, "w", encoding="utf-8").write(text)
    print("Version set to 1.0." + run)
