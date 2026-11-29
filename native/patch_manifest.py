import re

path = "android/app/src/main/AndroidManifest.xml"
s = open(path, encoding="utf-8").read()

perms = ["QUERY_ALL_PACKAGES", "REQUEST_INSTALL_PACKAGES", "REQUEST_DELETE_PACKAGES"]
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

open(path, "w", encoding="utf-8").write(s)
print(s)
