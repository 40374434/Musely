#!/bin/bash
set -e
cd "$(dirname "$0")/.."
export JAVA_HOME=$HOME/workspace/.toolchain/jdk17; export PATH=$JAVA_HOME/bin:$PATH
BT=$HOME/workspace/.toolchain/android-sdk/build-tools/34.0.0
AJ=$HOME/workspace/.toolchain/android-sdk/platforms/android-34/android.jar
VERSION_CODE=71
VERSION_NAME=1.9.41
# 构建形态：personal（默认，她个人版，预置弹幕/AI 默认值来自
# manual/personal-defaults.properties，不进源码包）/ release（正式分发，
# 无任何预置 token/Key）。MUSELY_FLAVOR=release bash manual/build-manual.sh
FLAVOR=${MUSELY_FLAVOR:-personal}
M=manual; rm -rf $M/work; mkdir -p $M/work/aars $M/work/flats $M/work/gen $M/work/classes $M/work/dex
# 生成 BuildFlags（覆盖源码内 release 安全默认值）
mkdir -p $M/work/gen/com/emily/musely
python3 - "$FLAVOR" "$M/personal-defaults.properties" > $M/work/gen/com/emily/musely/BuildFlags.java <<'PYEOF'
import sys, pathlib
flavor, props_path = sys.argv[1], sys.argv[2]
props = {}
if flavor == "personal" and pathlib.Path(props_path).exists():
    for line in pathlib.Path(props_path).read_text().splitlines():
        if "=" in line:
            k, v = line.split("=", 1); props[k.strip()] = v.strip()
def esc(s): return s.replace("\\", "\\\\").replace('"', '\\"')
personal = "true" if flavor == "personal" else "false"
print("package com.emily.musely;")
print("public final class BuildFlags {")
print("    private BuildFlags() {}")
print(f"    public static final boolean PERSONAL = {personal};")
print(f'    public static final String DANMAKU_DEFAULT_API = "{esc(props.get("danmakuApi",""))}";')
print(f'    public static final String AI_DEFAULT_URL = "{esc(props.get("aiUrl",""))}";')
print(f'    public static final String AI_DEFAULT_MODEL = "{esc(props.get("aiModel",""))}";')
print(f'    public static final String AI_DEFAULT_KEY = "{esc(props.get("aiKey",""))}";')
print("}")
PYEOF
echo "flavor: $FLAVOR"
# 解 AAR
for a in $M/deps/*.aar; do
  n=$(basename "$a" .aar); mkdir -p $M/work/aars/$n; unzip -qo "$a" -d $M/work/aars/$n
done
# 编译资源（app + 各 AAR res）
mkdir -p $M/work/flats/app && $BT/aapt2 compile --dir app/src/main/res -o $M/work/flats/app
for d in $M/work/aars/*/res; do
  if [ -d "$d" ]; then n=$(basename $(dirname "$d")); mkdir -p $M/work/flats/$n; $BT/aapt2 compile --dir "$d" -o $M/work/flats/$n; fi
done
# 链接
OVERLAYS=""
for f in $(find $M/work/flats -name '*.flat' -not -path '*/flats/app/*'); do OVERLAYS="$OVERLAYS -R $f"; done
# 各 AAR 的包名 -> --extra-packages 生成库 R 类（缺了 PlayerView 等库代码运行时 NoClassDefFoundError）
EXTRA_PKGS=""
for mf in $M/work/aars/*/AndroidManifest.xml; do
  pkg=$(grep -oE 'package="[^"]+"' "$mf" | head -1 | sed 's/package="//;s/"//')
  if [ -n "$pkg" ]; then EXTRA_PKGS="${EXTRA_PKGS:+$EXTRA_PKGS:}$pkg"; fi
done
echo "extra-packages: $EXTRA_PKGS"
$BT/aapt2 link -I $AJ --manifest app/src/main/AndroidManifest.xml -A app/src/main/assets \
  --java $M/work/gen --extra-packages "$EXTRA_PKGS" --auto-add-overlay --min-sdk-version 24 --target-sdk-version 34 \
  --version-code $VERSION_CODE --version-name $VERSION_NAME -o $M/work/base.apk $M/work/flats/app/*.flat $OVERLAYS
# classpath
CP=$AJ
for j in $M/deps/*.jar $M/work/aars/*/classes.jar; do CP="$CP:$j"; done
# 源码内 BuildFlags 是 release 默认值，构建时用生成的形态版本替代，避免重复类
find app/src/main/java $M/work/gen -name '*.java' ! -path 'app/src/main/java/com/emily/musely/BuildFlags.java' > $M/work/sources.txt
$JAVA_HOME/bin/javac -encoding UTF-8 -source 17 -target 17 -cp "$CP" -d $M/work/classes @$M/work/sources.txt
# d8
JARS=""
for j in $M/deps/*.jar $M/work/aars/*/classes.jar; do JARS="$JARS $j"; done
$BT/d8 --min-api 24 --lib $AJ --output $M/work/dex $(find $M/work/classes -name '*.class') $JARS
cd $M/work/dex && zip -q ../base.apk classes*.dex && cd ../../..
# 原生库（FFmpeg 音频解码）：universal 保留 armeabi-v7a/arm64-v8a/x86_64，去掉 x86 省体积
mkdir -p $M/work/lib
for abi in armeabi-v7a arm64-v8a x86_64; do
  mkdir -p $M/work/lib/$abi
  for so in $M/work/aars/*/jni/$abi/*.so; do [ -f "$so" ] && cp "$so" $M/work/lib/$abi/; done
done
cd $M/work && zip -qr base.apk lib && cd ../..
$BT/zipalign -f 4 $M/work/base.apk $M/work/aligned.apk
# release 签名：口令只从环境变量注入（或 ~/.config/musely/signing.env），脚本内不留明文
if [ -z "$MUSELY_KEYSTORE_PASSWORD" ] && [ -f "$HOME/.config/musely/signing.env" ]; then
  set -a; . "$HOME/.config/musely/signing.env"; set +a
fi
if [ -z "$MUSELY_KEYSTORE_PASSWORD" ]; then
  echo "缺少 MUSELY_KEYSTORE_PASSWORD 环境变量，无法 release 签名" >&2; exit 1
fi
export MUSELY_KEYSTORE_PASSWORD MUSELY_KEY_PASSWORD=${MUSELY_KEY_PASSWORD:-$MUSELY_KEYSTORE_PASSWORD}
$BT/apksigner sign --ks musely-release.jks --ks-pass env:MUSELY_KEYSTORE_PASSWORD \
  --key-pass env:MUSELY_KEY_PASSWORD \
  --out $M/Musely-$VERSION_NAME.apk $M/work/aligned.apk
# debug 签名
if [ ! -f $M/debug.jks ]; then
  $JAVA_HOME/bin/keytool -genkeypair -keystore $M/debug.jks -alias androiddebugkey -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass android -keypass android -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi
$BT/apksigner sign --ks $M/debug.jks --ks-pass pass:android --key-pass pass:android \
  --out $M/Musely-$VERSION_NAME-debug.apk $M/work/aligned.apk
ls -la $M/Musely-$VERSION_NAME.apk $M/Musely-$VERSION_NAME-debug.apk
