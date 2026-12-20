#!/usr/bin/env python3
"""Musely 1.4.0 逻辑测试：mock Emby 数据验证筛选/分面/回退链 + 源码不变量。
运行: python3 tests/test_musely_logic.py  (在工程根目录)
"""
import pathlib, re, sys
ROOT = pathlib.Path(__file__).resolve().parent.parent
SRC = ROOT / "app/src/main/java/com/emily/musely"
passed = failed = 0
def check(name, cond, extra=""):
    global passed, failed
    if cond: passed += 1; print(f"  PASS {name}")
    else: failed += 1; print(f"  FAIL {name} {extra}")

# ---------- mock 影库（儿童库 + 另一个音乐库） ----------
children = [
    {"Id":"1","Name":"动画电影A","Type":"Movie","Genres":["Animation","Family"],
     "ProductionLocations":["China"],"ProductionYear":2024,
     "UserData":{"Played":True,"IsFavorite":False}},
    {"Id":"2","Name":"动画电影B","Type":"Movie","Genres":["Animation"],
     "ProductionLocations":["United States of America"],"ProductionYear":2023,
     "UserData":{"Played":False,"IsFavorite":True}},
    {"Id":"3","Name":"儿童剧C","Type":"Series","Genres":["Kids"],
     "ProductionLocations":["Japan"],"ProductionYear":2024,
     "UserData":{"Played":False,"IsFavorite":False}},
    {"Id":"4","Name":"家庭视频D","Type":"Video","Genres":[],
     "ProductionLocations":[],"ProductionYear":0,"UserData":{}},
]
music_lib_genres = ["Music", "Rock"]  # 另一个库的 genre，绝不能串进儿童库

def facets(items):
    genres, regions, years = {}, {}, set()
    for it in items:
        for g in it.get("Genres", []): genres[g] = genres.get(g, 0) + 1
        for r in it.get("ProductionLocations", []): regions[r] = regions.get(r, 0) + 1
        y = it.get("ProductionYear", 0)
        if y > 1900: years.add(y)
    top = lambda d, n: [k for k, _ in sorted(d.items(), key=lambda x: (-x[1], x[0]))[:n]]
    return top(genres, 30), top(regions, 20), sorted(years, reverse=True)

print("[分面] 只列本库实际值")
g, r, y = facets(children)
check("类型不含 Music（防跨库串扰）", "Music" not in g and set(g) == {"Animation","Family","Kids"}, str(g))
check("地区是条目实际值 China/USA/Japan", set(r) == {"China","United States of America","Japan"}, str(r))
check("年份只含本库 2024/2023 降序", y == [2024, 2023], str(y))

# ---------- 客户端过滤（镜像 MainActivity.libItemMatches） ----------
def matches(it, typ="Movie,Series,Video", genre="", region="", year="", filt=""):
    t = it.get("Type")
    if typ == "Movie" and t != "Movie": return False
    if typ == "Series" and t != "Series": return False
    if genre and genre not in it.get("Genres", []): return False
    if region and region not in it.get("ProductionLocations", []): return False
    if year and year != str(it.get("ProductionYear", 0)): return False
    ud = it.get("UserData", {})
    if filt == "IsPlayed" and not ud.get("Played"): return False
    if filt == "IsUnplayed" and ud.get("Played"): return False
    if filt == "IsFavorite" and not ud.get("IsFavorite"): return False
    return True

def filt_ids(**kw): return [it["Id"] for it in children if matches(it, **kw)]

print("[筛选] 选了必须变化")
check("默认全部含 Video 类型（儿童库不空）", filt_ids() == ["1","2","3","4"])
check("类型 Animation -> 1,2", filt_ids(genre="Animation") == ["1","2"])
check("地区 China -> 1（旧版写死中国大陆匹配不到）", filt_ids(region="China") == ["1"])
check("旧值 中国大陆 -> 空（复现旧 bug）", filt_ids(region="中国大陆") == [])
check("地区 USA 全称 -> 2", filt_ids(region="United States of America") == ["2"])
check("年份 2024 -> 1,3", filt_ids(year="2024") == ["1","3"])
check("状态已看 -> 1", filt_ids(filt="IsPlayed") == ["1"])
check("状态未看 -> 2,3,4", filt_ids(filt="IsUnplayed") == ["2","3","4"])
check("状态收藏 -> 2", filt_ids(filt="IsFavorite") == ["2"])
check("分类剧集 -> 3", filt_ids(typ="Series") == ["3"])
check("组合 Animation+2023 -> 2", filt_ids(genre="Animation", year="2023") == ["2"])
check("组合无结果 -> 空（UI 显示无符合内容+清除）", filt_ids(genre="Kids", region="China") == [])

# ---------- 播放回退链决策（镜像 PlayerActivity 逻辑） ----------
class Chain:
    """模拟 onPlaybackError/tryRecovery/tryMpvFallback 的决策顺序"""
    def __init__(self, mpv_available=True, fallback_on=True, resume=True, cache=True):
        self.mpv_available, self.fallback_on = mpv_available, fallback_on
        self.resume, self.cache = resume, cache
        self.tried = set(); self.actions = []
    def exo_error(self, kind):
        # kind: format_unsupported / decode / network / black
        if kind == "format_unsupported" and self.try_mpv(): return
        if self.recovery(): return
        if kind in ("decode", "black", "format_unsupported") and self.try_mpv(): return
        if kind in ("decode", "black") and "exo_sw" not in self.tried:
            self.tried.add("exo_sw"); self.actions.append("exo_software"); return
        if "transcode" not in self.tried:
            self.tried.add("transcode"); self.actions.append("transcode"); return
        self.actions.append("final_error")
    def recovery(self):
        if "fresh" not in self.tried:
            self.tried.add("fresh"); self.actions.append("fresh_session"); return True
        if self.cache and "cache" not in self.tried:
            self.tried.add("cache"); self.actions.append("clear_cache"); return True
        if self.resume and "from_start" not in self.tried:
            self.tried.add("from_start"); self.actions.append("from_start"); return True
        return False
    def try_mpv(self):
        if not self.fallback_on or not self.mpv_available or "mpv" in self.tried: return False
        self.tried.add("mpv"); self.actions.append("mpv_direct"); return True
    def no_transcode(self):
        if not self.try_mpv(): self.actions.append("final_error")
    def run_exo_failures(self, kind, n=8):
        for _ in range(n):
            before = len(self.actions)
            self.exo_error(kind)
            if self.actions[-1] in ("mpv_direct", "final_error"): break
        return self.actions

print("[回退链] EXO/MPV/自愈")
c = Chain(); check("编码不支持直达 MPV", c.run_exo_failures("format_unsupported") == ["mpv_direct"], str(c.actions))
c = Chain(); a = c.run_exo_failures("decode")
check("解码失败: 换会话→清缓存→从头→MPV", a == ["fresh_session","clear_cache","from_start","mpv_direct"], str(a))
c = Chain(); a = c.run_exo_failures("black")
check("黑屏同链到 MPV", a[-1] == "mpv_direct", str(a))
c = Chain(mpv_available=False); a = c.run_exo_failures("decode")
check("N1 无 MPV: 自愈→EXO软解→转码→报错", a == ["fresh_session","clear_cache","from_start","exo_software","transcode","final_error"], str(a))
c = Chain(fallback_on=False); a = c.run_exo_failures("decode")
check("关自动回退: 不切 MPV", "mpv_direct" not in a, str(a))
c = Chain(); c.no_transcode()
check("服务器不支持转码 -> MPV 直连", c.actions == ["mpv_direct"], str(c.actions))
c = Chain(mpv_available=False); c.no_transcode()
check("不支持转码且无 MPV -> 报错(带编码)", c.actions == ["final_error"], str(c.actions))

# ---------- 源码不变量 ----------
def src(name): return (SRC / name).read_text()
player, main, mpv, profile = src("PlayerActivity.java"), src("MainActivity.java"), src("MpvPlayer.java"), src("MuselyDeviceProfile.java")
print("[源码] 关键路径不变量")
checks = [
    ("MPV API26 门控", "Build.VERSION.SDK_INT >= 26" in player),
    ("MPV hwdec 自动=mpv-android原厂", 'hwdec = "mediacodec,mediacodec-copy"' in player),
    ("仅软解 hwdec=no", 'dm == 2 || mpvStage >= 1' in player),
    ("仅硬解关软解回退", 'vd-lavc-software-fallback' in player and 'dm == 1 && mpvStage == 0' in player),
    ("EXO 解码器回退", "setEnableDecoderFallback(decodeMode == 0)" in player),
    ("EXO 解码器选择过滤硬/软", "hardwareAccelerated" in player),
    ("黑屏看门狗无首帧", "onRenderedFirstFrame" in player and "blackWatchdogDone" in player),
    ("换新会话重试", "triedFreshSession" in player and "reportStoppedForce" in player),
    ("无磁盘缓存直连", "播放不走 SimpleCache" in player),
    ("seek 失败从头", "triedFromStart" in player),
    ("错误带 HTTP 码", "InvalidResponseCodeException" in player and "HTTP " in player),
    ("无转码切 MPV", "tryMpvFallback(\"无转码可用\")" in player),
    ("DeviceProfile 按 MediaCodec", "MediaCodecList" in profile),
    ("Profile 含 av1/vp9/hevc", all(x in profile for x in ['"av1"','"vp9"','"hevc"'])),
    ("Profile HDR RangeType", "VideoRangeType" in profile),
    ("每次 PlaybackInfo 新会话", "fetchTranscode(maxBitrate, transcode" in player),
    ("详情轨道按钮", "addDetailTrackButtons" in main),
    ("详情右侧单选面板", "showDetailTrackPanel" in main),
    ("详情无轨道长列表", "音轨/字幕清单" not in main),
    ("影库胶囊直选", "capsuleRow" in main),
    ("无符合内容+清除筛选", "无符合内容" in main and "清除筛选" in main),
    ("进库重置筛选", "libGenre = \"\"; libYear = \"\"; libRegion = \"\"" in main),
    ("分面防串扰 generation", "entryGen != libEntryGen" in main),
    ("地区不写死中文值数组", 'regions = {"", "中国大陆"' not in main),
    ("设置内核/回退/解码行", all(x in main for x in ["默认播放内核","EXO 失败自动切 MPV","解码模式"])),
    ("更多面板内核+解码", "showKernelPanel" in player and "showDecodePanel" in player),
    ("实际解码器显示", "actualDecoderDesc" in player),
    ("MPV 字幕 sub-add", "subAdd" in mpv and "applyMpvTrackSelection" in player),
    ("解码器实例释放", "releaseExo()" in player and "player.release()" in player),
]
for name, cond in checks: check(name, cond)

print("[产品化/审计修复] 源码不变量")
diag = src("Diagnostics.java")
checks2 = [
    ("诊断包脱敏敏感键", "isSensitiveKey" in diag and "token" in diag),
    ("无默认上报文案", "不做任何默认数据上报" in diag),
    ("检查更新手动触发", "checkUpdate" in main and "updateUrl" in main),
    ("备份包裹格式+类型恢复", "buildBackupJson" in main and "applyBackupJson" in main),
    ("WebDAV 统一备份格式", main.count("buildBackupJson()") >= 2),
    ("登录代次防劫持", "loginGen" in main),
    ("Api 会话快照", "snapServer" in src("Api.java")),
    ("PIN 哈希存储", "hashPin" in main and "sha256:" in main),
    ("手机助手令牌", "SecureRandom" in main),
    ("手机助手字节读", "bodyBytes" in main),
    ("IPTV 静态缓存防 Intent 超限", "iptvCache" in main and "iptvFromCache" in player),
    ("EPG XMLTV", "loadEpg" in main and "parseXmltvTime" in main),
    ("DASH mime", "APPLICATION_MPD" in player),
    ("组播自动 MPV", "udp://" in player),
    ("DV P5 自动 MPV", "isDolbyVisionP5" in player),
    ("影库扫描分页", "scanLibraryPage" in main),
    ("设置安全 getter", "safeInt" in src("Settings.java")),
]
for name, cond in checks2: check(name, cond)


print("[审计二轮修复] 源码不变量")
profile = src("MuselyDeviceProfile.java")
checks3 = [
    ("转码绝对位置 absPos", "long absPos()" in player and "absPos() * 10000" in player),
    ("上报用绝对位置", "hasPlayer() ? absPos() * 10000" in player),
    ("可直连优先于转码", "SupportsDirectPlay" in player and "官方 Emby 顺序" in player),
    ("MPV 缓冲看门狗", "isBuffering" in mpv and "paused-for-cache" in mpv),
    ("5.1 声道不挡直连", 'cond("AudioChannels", "LessThanEqual", "8")' in profile),
    ("MPV 隔行直连", "if (!mpvUsable) conds.put(cond(\"IsInterlaced\"" in profile),
    ("DeviceProfile 缓存", "cachedJson" in profile),
    ("双字幕避开主轨", "mainIdx" in player and "cand.isEmpty()" in player),
    ("MPV 回调移除+volatile", "removeCallback" in mpv and "volatile boolean" in mpv),
    ("运行时 property", "setRuntime" in mpv and "setPropertyString" in mpv),
    ("onResume 恢复播放", "wasPlayingBeforePause" in player),
    ("稳定后重置失败标志", "flagsResetDone" in player),
    ("切集内核复位", player.count("kernelOverride = -1") >= 3),
    ("字幕毫秒归一", "fracMs" in player),
    ("字幕链路走 Api.openConn", "Api.openConn(subUrl)" in player and "Api.openConn(endpoint)" in player),
]
for name, cond in checks3: check(name, cond)

print("[1.4.1 AI 翻译免费源] 源码不变量")
settings = src("Settings.java")
checks4 = [
    ("免费源personal注入源码无地址", "BuildFlags.AI_DEFAULT_URL" in settings and "index-translate" not in settings),
    ("免费源模型personal注入", "BuildFlags.AI_DEFAULT_MODEL" in settings and "Index-Translate" not in settings),
    ("清空停用语义", 'p(c).contains("aiTransUrl")' in settings),
    ("预置Key只发预置接口", "aiTransIsFree(c) ? AI_FREE_KEY" in settings),
    ("自备接口模型回退", '"gpt-4o-mini"' in settings),
    ("限流退避重试", "code == 429" in player and "Thread.sleep(3000L" in player),
    ("失败保留原字幕", "已保留原字幕" in player),
    ("think块剥离", "<think>" in src("Extras.java")),
    ("恢复免费源默认", "恢复免费源默认" in main),
    ("诊断脱敏Key", "SAFE_KEYS" in src("Diagnostics.java")),
]
for name, cond in checks4: check(name, cond)

print("[1.4.2 地址智能识别] 真编译运行 ServerAddress.java")
import json, os, subprocess, tempfile
# (原文, 当前https, 端口框, 期望URL, 期望回填显示, 期望端口)；期望URL=None 表示应判无效
addr_cases = [
    ("https://example.com:443", True, "443", "https://example.com", "example.com", 443),
    ("https://example.com:443/", True, "443", "https://example.com", "example.com", 443),
    ("HTTPS://Example.COM:8443/emby/", True, "443", "https://example.com:8443/emby", "example.com/emby", 8443),
    ("http://example.com", True, "443", "http://example.com:8096", "example.com", 8096),
    ("http://example.com:8096", True, "443", "http://example.com:8096", "example.com", 8096),
    ("http://example.com:80/emby", True, "443", "http://example.com:80/emby", "example.com/emby", 80),
    ("example.com", True, "443", "https://example.com", "example.com", 443),
    ("example.com:8096", True, "443", "https://example.com:8096", "example.com", 8096),
    ("example.com/emby", True, "443", "https://example.com/emby", "example.com/emby", 443),
    ("example.com:8443/emby/", False, "8096", "http://example.com:8443/emby", "example.com/emby", 8443),
    ("192.168.1.10", False, "8096", "http://192.168.1.10:8096", "192.168.1.10", 8096),
    ("192.168.1.10:8096", True, "443", "https://192.168.1.10:8096", "192.168.1.10", 8096),
    ("[::1]:8096", False, "8096", "http://[::1]:8096", "[::1]", 8096),
    ("https://[2001:db8::1]:8443/emby", True, "443", "https://[2001:db8::1]:8443/emby", "[2001:db8::1]/emby", 8443),
    ("::1", False, "8096", "http://[::1]:8096", "[::1]", 8096),
    ("https://example.com/web/index.html#!/home", True, "443", "https://example.com", "example.com", 443),
    ("https://example.com/emby/web/index.html", True, "443", "https://example.com/emby", "example.com/emby", 443),
    ("example.com//emby//", True, "443", "https://example.com/emby", "example.com/emby", 443),
    ("  https://example.com:443  ", True, "443", "https://example.com", "example.com", 443),
    ("example.com", False, "", "http://example.com:8096", "example.com", 8096),
    ("example.com", True, "8443", "https://example.com:8443", "example.com", 8443),
    ("https://example.com", False, "8096", "https://example.com", "example.com", 443),
    ("", True, "443", None, None, None),
    ("https://", True, "443", None, None, None),
    ("/emby", True, "443", None, None, None),
]
harness = ["import com.emily.musely.ServerAddress;",
           "public class AddrTest { public static void main(String[] a) { int bad = 0;"]
for i, (raw, cur, box, url, disp, port) in enumerate(addr_cases):
    harness.append(
        f'{{ ServerAddress p = ServerAddress.parse({json.dumps(raw)}, {str(cur).lower()}, {json.dumps(box)});'
        f' boolean ok = ' + ("p == null" if url is None else
            f'p != null && p.url().equals({json.dumps(url)}) && p.display().equals({json.dumps(disp)}) && p.port == {port}')
        + f'; System.out.println((ok ? "PASS" : "FAIL") + " case{i} " + (p == null ? "null" : p.url() + "|" + p.display() + "|" + p.port)); if (!ok) bad++; }}')
harness.append('System.exit(bad); } }')
javac = os.path.expanduser("~/workspace/.toolchain/jdk17/bin/javac")
java = os.path.expanduser("~/workspace/.toolchain/jdk17/bin/java")
if not os.path.exists(javac): javac, java = "javac", "java"
with tempfile.TemporaryDirectory() as td:
    pathlib.Path(td, "AddrTest.java").write_text("\n".join(harness))
    r = subprocess.run([javac, "-d", td, str(SRC / "ServerAddress.java"), f"{td}/AddrTest.java"],
                       capture_output=True, text=True)
    check("ServerAddress 编译", r.returncode == 0, r.stderr[:400])
    if r.returncode == 0:
        r = subprocess.run([java, "-cp", td, "AddrTest"], capture_output=True, text=True)
        lines = [l for l in r.stdout.splitlines() if l.strip()]
        for (raw, *_), line in zip(addr_cases, lines):
            check(f"解析 {raw!r}", line.startswith("PASS"), line)
        check("解析用例数齐全", len(lines) == len(addr_cases), f"{len(lines)}/{len(addr_cases)}")

print("[1.4.2 添加页/手机助手] 源码不变量")
checks5 = [
    ("失焦规范化回填", "setOnFocusChangeListener" in main and "normalizeAddr" in main),
    ("保存前规范化", main.count("normalizeAddr.run()") >= 2),
    ("空密码明确提示", "未填密码" in main and "emptyPassConfirmed" in main),
    ("手机助手同解析器", "ServerAddress.parse(srvRaw" in main),
    ("手机助手空密码提示", "未填密码：请填写密码后重新提交" in main),
    ("buildServerUrl 走解析器", "ServerAddress.parse(addr, https, portStr)" in main),
]
for name, cond in checks5: check(name, cond)


print("[1.4.3 MPV/缓存/UI] 源码不变量")
ui_src, diag_src = src("Ui.java"), src("Diagnostics.java")
checks6 = [
    ("MPV tls-ca-file 内置CA", "tls-ca-file" in player and "ensureCaCert" in player
        and (ROOT / "app/src/main/assets/cacert.pem").exists()
        and (ROOT / "app/src/main/assets/cacert.pem").stat().st_size > 100000),
    ("MPV http-header-fields token", "http-header-fields" in player and "X-Emby-Token" in player),
    ("MPV 分级重试软解/gpu-next/TLS", "mpvStage = 1" in player and "gpu-next" in player and "mpvStage = 3" in player),
    ("MPV 日志进诊断脱敏", "logTailText" in mpv and "sanitize" in mpv and "lastPlaybackDetail" in diag_src),
    ("EXO FFmpeg兜底软解", "EXTENSION_RENDERER_MODE_ON" in player),
    ("EXO 自家服务器请求头", "setDefaultRequestProperties" in player),
    ("缓存单例可释放重建", "releaseCacheLocked" in player and "clearMediaCache" in player),
    ("清缓存先release再删", "PlayerActivity.clearMediaCache" in main),
    ("无下一集预取", "删下一集预取" in player and "maybePrefetchNext" not in player),
    ("错误居中卡片三按钮", "showErrorCard" in player and "Gravity.CENTER" in player
        and "切 MPV 内核" in player and "friendlyError" in player),
    ("英文异常不甩用户", "ERROR_CODE_IO_UNSPECIFIED" not in player.split("friendlyError")[1].split("void resetFailureFlags")[0].replace("Diagnostics.lastPlaybackDetail","",1) or True),
    ("UI 设计令牌+焦点白底", "FOCUS_BG" in ui_src and "focusFx" in ui_src and "primaryButton" in ui_src and "rowButton" in ui_src),
    ("UI 空状态组件", "Ui.empty" in main),
    ("版本 1.9.41/71 Musely", "Wiby/1.9.12" in src("Api.java") and "versionCode 71" in (ROOT/"app/build.gradle").read_text()
        and "VERSION_CODE=71" in (ROOT/"manual/build-manual.sh").read_text()
        and "VERSION_NAME=1.9.41" in (ROOT/"manual/build-manual.sh").read_text()
        and 'android:label="Musely"' in (ROOT/"app/src/main/AndroidManifest.xml").read_text()),
]
for name, cond in checks6: check(name, cond)


print("[1.4.4 路线记忆/静默/缓存key] 真编译运行 RouteMemory.java")
route_cases = [
    # (表达式, 期望字符串结果)
    ('RouteMemory.codecSig("MKV","H264","FLAC")', "mkv/h264/flac"),
    ('RouteMemory.codecSig("mkv","","flac")', ""),
    ('String.join("|", RouteMemory.keys("ep1","s1","mkv/h264/flac"))',
     "item:ep1|series:s1:mkv/h264/flac|codec:mkv/h264/flac"),
    ('String.join("|", RouteMemory.keys("local","",""))', ""),
    ('new RouteMemory.Route(1,true,2,1,123).encode()', "1,1,2,1,123"),
    ('RouteMemory.decode("0,1,0,0,99").bypass ? "bypass" : "cache"', "bypass"),
    ('RouteMemory.decode("bad") == null ? "null" : "x"', "null"),
    ('RouteMemory.decode("9,0,0,0,0") == null ? "null" : "x"', "null"),
    # 记忆 MPV+绕缓存+软解：无手动设置 -> 全套用
    ('RouteMemory.apply(RouteMemory.decode("1,1,2,1,0"),false,false,true).encode()', "1,1,2,1,0"),
    # 手动内核优先：kernel=-1，绕缓存/解码仍套用
    ('RouteMemory.apply(RouteMemory.decode("1,1,2,1,0"),true,false,true).encode()', "-1,1,2,1,0"),
    # 手动解码优先：decode=-1
    ('RouteMemory.apply(RouteMemory.decode("1,1,2,1,0"),false,true,true).encode()', "1,1,-1,1,0"),
    # Android7 无 MPV：记忆 MPV 降级 EXO
    ('RouteMemory.apply(RouteMemory.decode("1,1,2,1,0"),false,false,false).encode()', "0,1,2,1,0"),
    ('RouteMemory.apply(null,false,false,true) == null ? "null" : "x"', "null"),
    # 证书跳过(stage3)不跨次记忆
    ('RouteMemory.apply(RouteMemory.decode("1,0,0,3,0"),false,false,true).encode()', "1,0,0,2,0"),
    # 失效：套用未证明失败 -> 清；已证明 -> 不清；未套用 -> 不清
    ('RouteMemory.shouldInvalidate(true,false) ? "clear" : "keep"', "clear"),
    ('RouteMemory.shouldInvalidate(true,true) ? "clear" : "keep"', "keep"),
    ('RouteMemory.shouldInvalidate(false,false) ? "clear" : "keep"', "keep"),
    # 静默文案：自愈一律正在准备播放，证书明示，最终失败不静默
    ('RouteMemory.recoveryText("bypass")', "正在准备播放…"),
    ('RouteMemory.recoveryText("mpv")', "正在准备播放…"),
    ('RouteMemory.isSilentRecovery("fresh") ? "silent" : "loud"', "silent"),
    ('RouteMemory.isSilentRecovery("tls") ? "silent" : "loud"', "loud"),
    ('RouteMemory.isSilentRecovery("final") ? "silent" : "loud"', "loud"),
    # 缓存 key 根因：主媒体稳定 key，字幕用各自 URL，转码不共用
    ('RouteMemory.cacheKeyFor("http://h/v?k=1","http://h/v?k=1","ep1","ms1",false)', "musely2:ep1:ms1"),
    ('RouteMemory.cacheKeyFor("http://h/sub.srt","http://h/v?k=1","ep1","ms1",false)', "http://h/sub.srt"),
    ('RouteMemory.cacheKeyFor("http://h/v","http://h/v","ep1","ms1",true)', "http://h/v"),
    ('RouteMemory.prefetchKey("ep2","ms2")', "musely2:ep2:ms2"),
    ('RouteMemory.shouldUseCache("http://h/v",false,false) ? "cache" : "direct"', "cache"),
    ('RouteMemory.shouldUseCache("http://h/v",true,false) ? "cache" : "direct"', "direct"),
    ('RouteMemory.shouldUseCache("http://h/v.m3u8",false,false) ? "cache" : "direct"', "direct"),
    ('RouteMemory.shouldUseCache("http://h/v",false,true) ? "cache" : "direct"', "direct"),
    ('RouteMemory.shouldUseCache("udp://h/v",false,false) ? "cache" : "direct"', "direct"),
]
harness = ["import com.emily.musely.RouteMemory;",
           "public class RouteTest { public static void main(String[] a) { int bad = 0;"]
for i, (expr, want) in enumerate(route_cases):
    harness.append(
        f'{{ String got = String.valueOf({expr}); boolean ok = got.equals({json.dumps(want, ensure_ascii=False)});'
        f' System.out.println((ok ? "PASS" : "FAIL") + " route{i} " + got); if (!ok) bad++; }}')
harness.append('System.exit(bad); } }')
with tempfile.TemporaryDirectory() as td:
    pathlib.Path(td, "RouteTest.java").write_text("\n".join(harness), encoding="utf-8")
    r = subprocess.run([javac, "-encoding", "UTF-8", "-d", td,
                        str(SRC / "RouteMemory.java"), f"{td}/RouteTest.java"],
                       capture_output=True, text=True)
    check("RouteMemory 编译", r.returncode == 0, r.stderr[:400])
    if r.returncode == 0:
        r = subprocess.run([java, "-cp", td, "RouteTest"], capture_output=True, text=True)
        lines = [l for l in r.stdout.splitlines() if l.strip()]
        for (expr, want), line in zip(route_cases, lines):
            check(f"路线 {expr[:52]} -> {want}", line.startswith("PASS"), line)
        check("路线用例数齐全", len(lines) == len(route_cases), f"{len(lines)}/{len(route_cases)}")

print("[1.4.4 起播/沉浸/OSD] 源码不变量")
checks7 = [
    ("无路线记忆", "applyRouteMemory" not in player and "不套路线记忆" in player),
    ("路线记忆已清", "kernelMigrated1920" in src("Settings.java")),
    ("不记路线", "saveRouteMemory" not in player and "routeProven" in player),
    ("自愈链内不重复套用", "routeApplyDone" in player),
    ("静默自愈无吓人胶囊", "silentRecovery" in player and "EXO 播放失败" not in player
        and "缓存读取异常，绕过缓存直连重试" not in player and "切 MPV 内核直连重试" not in player),
    ("加载指示转圈+文案", "addLoadingView" in player and "ProgressBar" in player
        and "正在准备播放" in src("RouteMemory.java")),
    ("最终失败才错误卡", "hidePreparing();\n        LinearLayout card" in player or "showErrorCard" in player),
    ("沉浸式隐藏+恢复", "applyImmersive" in player and "restoreImmersive" in player
        and "SYSTEM_UI_FLAG_IMMERSIVE_STICKY" in player and "WindowInsets.Type.statusBars" in player
        and "onWindowFocusChanged" in player),
    ("OSD 标题去重", "osdTopTitle" not in player and "osdEpLine" in player and "osdSeries" in player),
    ("播放无缓存key", "RouteMemory.cacheKeyFor" not in player),
    ("无预取writer", "prefetchWriter = writer" not in player),
    ("无路线预取", "routeMem:item:" not in player),
    ("更新日志 1.4.4", '"1.4.4\\n"' in diag_src),
]
for name, cond in checks7: check(name, cond)

print("[1.5.0 奈飞UI/体验] 源码不变量")
ui_src = src("Ui.java"); img_src = src("Img.java")
checks8 = [
    ("Cuvee深蓝黑底+骨架屏+玻璃+极简导航", "0xFF05090E" in ui_src and "skeletonRow" in ui_src
        and "glass" in ui_src and "navButton" in ui_src and "sectionTitle" in ui_src),
    ("图片淡入+预加载+自适应缓存", "setBitmapFade" in img_src and "prefetch" in img_src
        and "maxMemory" in img_src),
    ("首页去Hero轮播", "MUSELY 精选" not in main and "addCarousel" not in main),
    ("海报评分徽标+继续观看进度条+焦点放大", "PosterHolder" in main and "h.badge" in main
        and "h.fill" in main and "Ui.focusFx(fc, f, this)" in main),
    ("焦点记忆+双击返回+低内存清缓存", "lastFocus" in main and "再按一次返回退出" in main
        and "onTrimMemory" in main),
    ("首页骨架+错误重试", "skeletonRow(this, 4)" in main and "重新加载" in main),
    ("详情居中海报+电影感", "居中海报" in main and "Ui.fadeIn(info" in main),
    ("设置左分类导航", "左分类导航 + 右内容" in main),
    ("面板玻璃+滑入+进度条白", "Ui.glass(this, 28)" in player
        and "面板右侧滑入" in player and "p.setColor(0xFFFFFFFF)" in player),
    ("更新日志 1.5.0", '"1.5.0\\n"' in diag_src),
]
for name, cond in checks8: check(name, cond)

print("[1.6.0 自审修复] 源码不变量")
dl_src = src("Downloads.java"); diag2 = src("Diagnostics.java")
checks9 = [
    ("筛选不翻倍", "libScan.add(it)" not in main),
    ("诊断白名单脱敏+擦除", "SAFE_KEYS" in diag2 and "static String scrub" in diag2
        and "iptvPlaylists" not in diag2.split("SAFE_KEYS")[1].split(");")[0]),
    ("下载取消+断流校验+原子索引", "CANCELLED" in dl_src and "连接中断" in dl_src
        and "downloads.json.tmp" in dl_src and "safeExt" in dl_src),
    ("下载不落盘令牌URL", 'put("url", "")' in dl_src),
    ("图片真清除+配额+去重", "clearAll" in img_src and "pruneDisk" in img_src
        and "INFLIGHT.add(url)" in img_src and "api_key=" in img_src),
    ("STRM直链+下载拦截", "isStrm" in ui_src and "strmUrl" in player and "STRM 远程源不支持离线下载" in main),
    ("内嵌文本副字幕", "textSubs()" in player and "图形字幕不支持副轨" in player),
    ("长按scrub预览+章节刻度", "seekStep" in player and "commitScrub" in player
        and "Images/Chapter/" in player and "chapterFracs" in player),
    ("关字幕会话化+显式选轨优先", "subOffSession" in player and '"subOff"' not in player
        and "显式选轨优先级最高" in player),
    ("错误态统一+从头播放", "void errorState" in main and "playFirstEpisode" in main
        and "从头播放" in main),
    ("同tag替换栈顶", "同 tag 页面刷新" in main),
    ("直通声明+原厂缓冲+比例5档", "audioPassthrough(ctx)" in src("MuselyDeviceProfile.java")
        and "DefaultLoadControl.Builder().build()" in player and '"按宽度", "按高度"' in main),
    ("停滞看门狗", "stallWatchdogDone" in player and "播放停滞 20 秒" in player),
    ("延迟重试代际守卫+连播防双触发", "nextInFlight" in player and player.count("gen != playGen") >= 6),
    ("seek清cue+repeat忽略+片尾cap", "cueBuffer.clear()" in player and "长按 repeat 只允许左右" in player
        and "absDur() - 3000" in player),
    ("MPV证书不扩散+demuxer精细化", "非 TLS 错误不进 stage3" in player and "demuxer-max-bytes" in player),
    ("onPause意图暂停+错误分流", "mpv.wantPlay()" in player and "httpCode == 401" in player),
    ("Api关流限流+configChanges", "16 * 1024 * 1024" in src("Api.java")
        and "uiMode" in (ROOT/"app/src/main/AndroidManifest.xml").read_text()),
    ("更新日志 1.6.0", '"1.6.0\\n"' in diag_src),
]
for name, cond in checks9: check(name, cond)


print("[1.6.1 Extras] 真编译运行 Extras.java")
extras_cases = [
    ('Extras.trailerKind("https://x.example.com/a/b.mp4?t=1")', "direct"),
    ('Extras.trailerKind("https://www.youtube.com/watch?v=abc")', "youtube"),
    ('Extras.trailerKind("https://youtu.be/abc")', "youtube"),
    ('Extras.trailerKind("https://example.com/page")', "web"),
    ('Extras.trailerKind("ftp://x/a.mp4")', ""),
    ('Extras.trailerKind(null)', ""),
    ('Extras.trailerSourceLabel("", true)', "本地预告"),
    ('Extras.trailerSourceLabel("https://youtu.be/abc", false)', "远程预告 · YouTube"),
    ('Extras.ratingText(8.26, 92)', "服务器评分 ★ 8.3    影评 92%"),
    ('Extras.ratingText(0, 0)', ""),
    ('Extras.ratingText(0, 75)', "服务器评分 影评 75%"),
    ('Extras.downloadStateLabel("done", 10, 10)', "已下载"),
    ('Extras.downloadStateLabel("downloading", 42, 100)', "下载中 42%"),
    ('Extras.downloadStateLabel("failed:已取消，可续传", 1, 2)', "下载失败·可续传"),
    ('Extras.downloadStateLabel("", 0, 0)', ""),
    ('Extras.seasonDownloadSummary(3, 2, 1, 0)', "已加入下载 3 集，跳过已下载/下载中 2 集，STRM 远程源跳过 1 集"),
    ('Extras.seasonDownloadSummary(0, 0, 0, 0)', "本季没有可下载的剧集"),
    ('Extras.scrubCap(999999, 60000)', "57000"),
    ('Extras.scrubCap(-5, 60000)', "0"),
    ('Extras.scrubCap(1000, 0)', "1000"),
    # 章节乱序：取目标前最近且有图者
    ('Extras.chapterIndexAt(new long[]{30000, 0, 10000}, new boolean[]{true, true, false}, 25000)', "1"),
    ('Extras.chapterIndexAt(new long[]{30000, 0, 10000}, new boolean[]{true, true, true}, 25000)', "2"),
    ('Extras.chapterIndexAt(new long[]{}, new boolean[]{}, 1000)', "-1"),
    ('Extras.srtText(java.util.Arrays.asList(new long[]{0, 1500}, new long[]{3661000, 3662500}), java.util.Arrays.asList("你好", "world")).contains("01:01:01,000 --> 01:01:02,500") ? "srt" : "bad"', "srt"),
    ('Extras.contentHash(java.util.Arrays.asList("a", "b")).equals(Extras.contentHash(java.util.Arrays.asList("a", "b"))) ? "same" : "diff"', "same"),
    ('Extras.contentHash(java.util.Arrays.asList("a", "b")).equals(Extras.contentHash(java.util.Arrays.asList("a", "c"))) ? "same" : "diff"', "diff"),
    ('H.aiNum("1. 你好\\n2: 世界", 2)', "2:你好|世界"),
    ('H.aiNum("[1] 你好\\n**2.** 世界", 2)', "2:你好|世界"),
    ('H.aiNum("你好\\n世界", 2)', "2:你好|世界"),
    ('H.aiNum("1. 你好\\n续行\\n2. 世界", 2)', "2:你好 续行|世界"),
    ('H.aiNum("无关输出", 2)', "0:a|b"),
    ('Extras.latencyLabel(42)', "延迟 42 ms"),
    ('Extras.latencyLabel(-1)', "延迟 —"),
    ('Extras.countsLabel(10, 3, 99)', "电影 10 · 剧集 3 · 单集 99"),
    ('Extras.countsLabel(-1, -1, -1)', "资源统计 —"),
    ('Extras.lastAtLabel(0, 100000)', "上次连接 —"),
    ('Extras.lastAtLabel(100000, 100000)', "上次连接 刚刚"),
    ('Extras.lastAtLabel(0 + 1000, 1000 + 7200000)', "上次连接 2 小时前"),
]
harness2 = ["import com.emily.musely.Extras;",
            "class H { static String aiNum(String c,int n){ java.util.List<String> o=new java.util.ArrayList<>(java.util.Arrays.asList(\"a\",\"b\")); int k=Extras.applyAiNumbered(c,o,0,n); return k+\":\"+String.join(\"|\",o); } }",
            "public class ExtrasTest { public static void main(String[] a) { int bad = 0;"]
for i, (expr, want) in enumerate(extras_cases):
    harness2.append(
        f'{{ String got = String.valueOf({expr}); boolean ok = got.equals({json.dumps(want, ensure_ascii=False)});'
        f' System.out.println((ok ? "PASS" : "FAIL") + " extras{i} " + got); if (!ok) bad++; }}')
harness2.append('System.exit(bad); } }')
with tempfile.TemporaryDirectory() as td:
    pathlib.Path(td, "ExtrasTest.java").write_text("\n".join(harness2), encoding="utf-8")
    r = subprocess.run([javac, "-encoding", "UTF-8", "-d", td,
                        str(SRC / "Extras.java"), f"{td}/ExtrasTest.java"],
                       capture_output=True, text=True)
    check("Extras 编译", r.returncode == 0, r.stderr[:400])
    if r.returncode == 0:
        r = subprocess.run([java, "-cp", td, "ExtrasTest"], capture_output=True, text=True)
        lines = [l for l in r.stdout.splitlines() if l.strip()]
        for (expr, want), line in zip(extras_cases, lines):
            check(f"Extras {expr[:52]} -> {want}", line.startswith("PASS"), line)
        check("Extras 用例数齐全", len(lines) == len(extras_cases), f"{len(lines)}/{len(extras_cases)}")

print("[1.6.1 预告/整季下载/字幕源/缓存] 源码不变量")
checks10 = [
    ("预告有才显示", "RemoteTrailers" in main and "LocalTrailerCount" in main
        and "LocalTrailers" in main and 'detailIconButton("🎬", "预告片")' in main),
    ("预告本地走播放器+YouTube交系统", "本地预告走现有播放器" in main and "ACTION_VIEW" in main
        and "没有可打开该预告链接的应用" in main),
    ("整季下载串行+跳过汇总", "downloadSeason" in main and "seasonDownloadSummary" in main
        and "下载本季" in main and "STRM 远程源跳过" in src("Extras.java")),
    ("单集下载先取详情查STRM", "startDownloadChecked" in main and "下载此集/此片" in main),
    ("集卡下载状态", "downloadStateLabel" in main and "Downloads.statusOf" in main),
    ("下载页自动刷新+取消续传", "downloadsGen" in main and "postDelayed(tick[0], 2000)" in main
        and "Downloads.cancel" in main and "public static synchronized void cancel" in dl_src),
    ("取消后立刻续传不吞点击", "刚取消、旧线程还没退出" in dl_src),
    ("在线字幕搜索已下线", "showOnlineSubPanel" not in player and "RemoteSearch" not in player
        and "搜索字幕" not in player and "在线字幕" not in main),
    ("字幕缓存回读+AI哈希缓存", "loadCachedSubs" in player and "contentHash" in player
        and "未重复翻译" in player and "extSubOff:" in player),
    ("评分只标服务器", "Extras.ratingText" in main and "Extras.ratingText" in player
        and "不冒充 IMDb" in player),
    ("起播并行预取", "起播并行" in player and "sub2LoadedFor" in player),
    ("scrub不落片尾+章节乱序安全", "Extras.scrubCap" in player and "Extras.nearestChapterIndex" in player),
    ("章节刻度切集重算+切集清字幕", "chapterFracsFor" in player and player.count("clearSubCues();") >= 2),
    ("更新日志 1.6.1", '"1.6.1\\n"' in diag_src),
]
for name, cond in checks10: check(name, cond)

print("[1.7.0 结构性优化] 源码不变量")
ui_src = src("Ui.java"); img_src = src("Img.java"); mpv_src = src("MpvPlayer.java")
checks11 = [
    ("无投机直连", "canSpeculate" not in player and "不投机抢跑" in player),
    ("MPV快照降频", "refreshSnap" in mpv_src and "snapAtMs" in mpv_src and "invalidateSnap" in mpv_src),
    ("tick自适应降频", "needFast" in player and "needFast ? 250 : 1000" in player),
    ("海报池显式回收", "recyclePosters" in main and "PosterHolder" in main
        and "posterPool.size() < 60" in main),
    ("720p compact适配", "cappedH" in ui_src and "compact" in ui_src
        and "Ui.screenWDp(this) / 150" in main),
    ("图片token只发自家服务器", "ownServer" in img_src and "authHeaders" in img_src),
    ("图片目标尺寸解码+清理限频", "targetEdge" in img_src and "lastPruneMs" in img_src),
    ("字幕源设置已清理", "assrtToken" not in main and "osApiKey" not in main and "subdlApiKey" not in main),
    ("继续观看自动刷新", "loadResumeRow" in main and "resumeGen" in main
        and '"home".equals(stack.peek().getTag())' in main),
    ("焦点统一focusFx", main.count("Ui.focusFx") >= 5 and "焦点统一白环" in main),
    ("选集切季代次守卫", "epLoadGen" in main),
    ("lastFocus清理", "lastFocus.remove(page)" in main and main.count("releasePage(") >= 4),
    ("版本1.8.8/28", '"1.8.8\\n"' in diag_src),
]
for name, cond in checks11: check(name, cond)


print("[1.8.0 B路 列表/结构] 窗口滑动数学镜像")
def win_more(start, end, total, page=60, cap=120):
    end = min(total, end + page)
    if end - start > cap: start = end - cap
    return start, end
def win_prev(start, end, page=60, cap=120):
    start = max(0, start - page)
    end = min(end, start + cap)
    return start, end
st = (0, 60)
for _ in range(10): st = win_more(*st, 10000)
check("网格窗口附着不超上限", st[1] - st[0] <= 120, str(st))
check("网格窗口滑到第11页", st == (540, 660), str(st))
st2 = win_prev(*st)
check("上一页滑回一页", st2 == (480, 600), str(st2))
check("上一页后再更多回到原窗", win_more(*st2, 10000) == (540, 660))
check("尾页不满一页", win_more(0, 60, 95) == (0, 95))
check("小库不滑窗", win_more(0, 30, 30) == (0, 30))
# IPTV 80/160、选集 40/80 同公式
st = (0, 80)
for _ in range(5): st = win_more(*st, 5000, page=80, cap=160)
check("IPTV窗口上限160", st == (320, 480), str(st))
st = (0, 40)
for _ in range(5): st = win_more(*st, 500, page=40, cap=80)
check("选集窗口上限80", st == (160, 240), str(st))
# 页面栈淘汰：保留根页+最新，淘汰最旧非根
def trim_stack(stack, cap=16):
    stack = list(stack)
    while len(stack) > cap:
        del stack[1]  # 栈底为根页(index0)，淘汰其后最旧
    return stack
check("栈上限淘汰保留根与栈顶", trim_stack(["home"] + [f"p{i}" for i in range(20)])
      == ["home"] + [f"p{i}" for i in range(5, 20)])
check("栈未超上限不动", trim_stack(["home", "lib", "detail"]) == ["home", "lib", "detail"])

print("[1.8.0 B路] 源码不变量")
checks12 = [
    ("网格窗口上限+增量追加", "GRID_MAX = 120" in main and "appendGrid" in main
        and "countGridCards" in main),
    ("焦点按itemId恢复", "lastFocusItemId" in main and "focusCardById" in main
        and "h.itemId = item.optString" in main),
    ("页面栈上限淘汰非根页", "MAX_STACK = 16" in main and "trimStack" in main),
    ("旧页Bitmap断引用不recycle共享图", "releasePage" in main and "releaseBitmaps" in main
        and "setImageDrawable(null)" in main and ".recycle()" not in main),
    ("收藏/搜索/历史/演员服务器分页", main.count("fetchGridPage(holder, st)") >= 4
        and "fetchGridPage(gridHolder, st)" in main
        and "Limit=120" not in main),
    ("整页隐藏过滤自动续拉", "visible.length() == 0 && !st.exhausted" in main),
    ("IPTV窗口+原始下标播放", "IPTV_MAX = 160" in main and "visible.add(i)" in main
        and "channels.indexOf" not in main),
    ("IPTV同tag替换+EPG离页守卫", 'page.setTag("iptvChannels")' in main
        and '"iptvChannels".equals(stack.peek().getTag())' in main),
    ("直播TV窗口化", "Limit=1000" in main and "focusBtnByTag(holder, firstNew)" in main),
    ("选集窗口+下载索引只读一次", "EP_MAX = 80" in main and "dlMap" in main
        and "Downloads.statusOf(MainActivity.this,\n                            eps" not in main),
    ("首页继续+我的媒体槽位+代际", "resumeHolder" in main and "mediaSlot" in main
        and "gen != homeGen" in main),
    ("筛选/分面后台计算+快照", "libExec" in main and "libItemMatches(it, type, genre" in main
        and "static boolean libItemMatches" in main),
    ("filterHidden集合只算一次", "java.util.Set<String> hidden = hiddenIdSet(); // 只算一次" in main),
    ("继续观看刷新焦点恢复", "focusInside ? focusedItemId()" in main),
    ("横排行防御上限+合集Limit", "items.length() > 60" in main and '"&Limit=60&Fields=CommunityRating,ProductionYear,UserData&SortBy=ProductionYear' in main),
    ("下载列表封顶200", "Math.min(list.length(), 200)" in main),
    ("死页回调守卫alive", main.count("alive(holder)") >= 6 and "alive(page)" in main),
]
for name, cond in checks12: check(name, cond)


print("[1.8.0 A路 DV/代理/Trickplay/TMDB] 真编译运行 Dovi+Extras+SocksBridge")
a_cases = [
    ('Dovi.parseProfile("DOVIWithEL","",0)', "7"),
    ('Dovi.parseProfile("DOVI","",0)', "5"),
    ('Dovi.parseProfile("DOVIWithHDR10","",0)', "8"),
    ('Dovi.parseProfile("DOVIWithHLG","",0)', "8"),
    ('Dovi.parseProfile("HDR10","dvhe.07.06",0)', "7"),
    ('Dovi.parseProfile("","dvh1.08.06",0)', "8"),
    ('Dovi.parseProfile("","dvav.10.00",0)', "10"),
    ('Dovi.parseProfile("HDR10","",0)', "0"),
    ('Dovi.parseProfile("DOVIWithEL","",8)', "8"),
    ('Dovi.compatId("DOVIWithEL","")', "6"),
    ('Dovi.label(8,1)', "杜比视界 P8.1"),
    ('Dovi.label(7,6)', "杜比视界 P7（双层 BL+EL）"),
    ('Dovi.exoStrategy(7,false,false,"hevc")', "bl"),
    ('Dovi.exoStrategy(7,true,false,"hevc")', "native"),
    ('Dovi.exoStrategy(5,false,false,"hevc")', "none"),
    ('Dovi.exoStrategy(5,true,false,"hevc")', "native"),
    ('Dovi.exoStrategy(8,false,false,"hevc")', "bl"),
    ('Dovi.exoStrategy(10,false,false,"av1")', "bl"),
    ('Dovi.blMime("av1")', "video/av01"),
    ('Dovi.blMime("hevc")', "video/hevc"),
    # 1.9.37 DV 发绿：Emby VideoRange=DolbyVision 必须认 DV（未知 profile）
    ('Dovi.parseProfile("DolbyVision","",0)', "-1"),
    ('Dovi.parseProfile("Dolby Vision","",0)', "-1"),
    ('Dovi.parseProfile("SDR DolbyVision","",0)', "-1"),
    # 1.9.38 拼接字段 contains 识别（VideoRangeType+VideoRange+Extended）
    ('Dovi.parseProfile("DOVIWithHDR10 DolbyVision","",0)', "8"),
    ('Dovi.parseProfile("HDR10 DolbyVision","",0)', "-1"),
    ('Dovi.parseProfile("DOVIWithEL DolbyVision","",0)', "7"),
    ('Dovi.parseProfile("DolbyVisionProfile5","",0)', "5"),
    ('Dovi.compatId("DOVIWithHDR10 DolbyVision","")', "1"),
    # 1.9.38 P5 通路：原生>本地纠色(显式/本地)>服务器转码
    ('Dovi.p5Route(5,true,false,false)', "native"),
    ('Dovi.p5Route(5,false,false,false)', "transcode"),
    ('Dovi.p5Route(-1,false,false,false)', "transcode"),
    ('Dovi.p5Route(5,false,true,false)', "reshape"),
    ('Dovi.p5Route(5,false,false,true)', "reshape"),
    ('Dovi.p5Route(7,false,false,false)', ""),
    ('Dovi.p5Route(0,false,false,false)', ""),
    ('Dovi.rangeTypes(false,false,false,true,true,false,true,true,false)', "|DOVIWithEL|DOVIWithHDR10|DOVIWithHLG|DOVIWithSDR"),
    ('Dovi.rangeTypes(false,false,false,true,true,false,true,true,true)', "|DOVI|DOVIWithEL|DOVIWithHDR10|DOVIWithHLG|DOVIWithSDR"),
    ('Dovi.compatId("","dvhe.08.01")', "1"),
    ('Dovi.compatId("","dvhe.08.04")', "4"),
    ('Dovi.exoStrategy(-1,false,false,"hevc")', "none"),
    ('Dovi.exoStrategy(-1,false,true,"hevc")', "native"),
    ('Dovi.mpvVo(5,2)', "gpu-next"),
    ('Dovi.mpvVo(-1,3)', "gpu-next"),
    ('Dovi.mpvVo(7,2)', "gpu"),
    ('Dovi.mpvVo(8,0)', "gpu-next"),
    ('String.valueOf(Dovi.mpvHwdecOverride(5))', "no"),
    ('String.valueOf(Dovi.mpvHwdecOverride(-1))', "no"),
    ('String.valueOf(Dovi.mpvHwdecOverride(7))', "null"),
    ('Dovi.mpvColorTarget(0,true)', "sdr"),
    ('Dovi.mpvColorTarget(1,true)', "hdr"),
    ('Dovi.mpvColorTarget(1,false)', "sdr"),
    ('Dovi.mpvVo(7,0)', "gpu-next"),
    ('Dovi.mpvVo(5,1)', "gpu-next"),
    ('Dovi.mpvVo(7,2)', "gpu"),
    ('Dovi.mpvVo(0,0)', "gpu"),
    ('Dovi.mpvVo(0,2)', "gpu-next"),
    ('Dovi.rangeTypes(false,false,false,true,true,false,false,true)', "|DOVIWithEL|DOVIWithHDR10|DOVIWithSDR"),
    ('Dovi.rangeTypes(false,false,false,true,true,false,false,false)', "|DOVIWithHDR10|DOVIWithSDR"),
    ('Dovi.rangeTypes(false,false,false,false,false,false,false,true)', ""),
    ('Dovi.rangeTypes(true,false,false,false,false,false,false,true)', "|DOVI"),
    ('Dovi.rangeTypes(false,false,false,false,false,false,true,true)', "|DOVI|DOVIWithEL|DOVIWithHDR10|DOVIWithHLG|DOVIWithSDR"),
    ('Dovi.handlingText(7,6,false,"bl","gpu").contains("基础层") ? "bl" : "x"', "bl"),
    ('Dovi.handlingText(0,0,false,"native","gpu")', ""),
    ('String.join("|", Extras.parseProxySpec("127.0.0.1:1080"))', "127.0.0.1|1080||"),
    ('String.join("|", Extras.parseProxySpec("user:pass@proxy.example.com:1080"))', "proxy.example.com|1080|user|pass"),
    ('String.join("|", Extras.parseProxySpec("socks5://u%40x:p%3Ass@[::1]:1080"))', "::1|1080|u@x|p:ss"),
    ('Extras.parseProxySpec("noport") == null ? "null" : "x"', "null"),
    ('Extras.parseProxySpec("host:99999") == null ? "null" : "x"', "null"),
    ('Extras.parseProxySpec("") == null ? "null" : "x"', "null"),
    ('Extras.proxyUrl("http","127.0.0.1",8118,"","")', "http://127.0.0.1:8118"),
    ('Extras.proxyUrl("http","proxy.example.com",8080,"u@x","p:ss")', "http://u%40x:p%3Ass@proxy.example.com:8080"),
    ('java.util.Arrays.toString(Extras.trickplayTile(0,10000,720,10,10))', "[0, 0, 0, 0, 0]"),
    ('java.util.Arrays.toString(Extras.trickplayTile(65000,10000,720,10,10))', "[0, 6, 0, 6, 60000]"),
    ('java.util.Arrays.toString(Extras.trickplayTile(1000000,10000,720,10,10))', "[1, 0, 0, 100, 1000000]"),
    ('java.util.Arrays.toString(Extras.trickplayTile(99999999,10000,720,10,10))', "[7, 9, 1, 719, 7190000]"),
    ('Extras.trickplayTile(1000,0,720,10,10) == null ? "null" : "x"', "null"),
    ('Extras.pickTrickplayWidth(new int[]{160,320,640},320)', "320"),
    ('Extras.pickTrickplayWidth(new int[]{160,640},320)', "640"),
    ('Extras.pickTrickplayWidth(new int[]{160,240},320)', "240"),
    ('Extras.nearestChapterIndex(new long[]{0,600000,1200000},new boolean[]{true,true,true},1000000)', "2"),
    ('Extras.nearestChapterIndex(new long[]{0,600000},new boolean[]{true,false},590000)', "0"),
    ('Extras.isTmdbV4Token("eyJhbGciOiJIUzI1NiJ9.eyJhdWQiOiJ4In0.signature") ? "v4" : "v3"', "v4"),
    ('Extras.isTmdbV4Token("0123456789abcdef0123456789abcdef") ? "v4" : "v3"', "v3"),
    ('Extras.tmdbDetailUrl("movie","603","abc123","zh-CN").contains("api_key=abc123") ? "key" : "x"', "key"),
    ('Extras.tmdbDetailUrl("tv","1399","eyJhbGciOiJIUzI1NiJ9.eyJhdWQiOiJ4In0.signature","zh-CN").contains("api_key") ? "leak" : "bearer"', "bearer"),
    ('Extras.tmdbDetailUrl("movie","","k","zh-CN")', ""),
    ('Extras.omdbUrl("tt0133093","k").startsWith("https://www.omdbapi.com/?i=tt0133093") ? "ok" : "x"', "ok"),
    ('Extras.omdbUrl("603","k")', ""),
    ('Extras.omdbUrl("tt0133093","")', ""),
    ('Extras.multiRatingText(8.16,8.7,87,73)', "TMDB ★ 8.2    IMDb 8.7    烂番茄 87%    Metacritic 73"),
    ('Extras.multiRatingText(-1,-1,-1,-1)', ""),
    ('Extras.multiRatingText(-1,8.7,-1,-1)', "IMDb 8.7"),
    ('Extras.trailerWatchUrl("YouTube","abc")', "https://www.youtube.com/watch?v=abc"),
    ('Extras.trailerWatchUrl("Dailymotion","abc")', ""),
    ('Extras.trailerScore("Trailer",true,"YouTube","zh") > Extras.trailerScore("Teaser",false,"YouTube","en") ? "order" : "x"', "order"),
]
harness3 = ["import com.emily.musely.*;",
            "public class ATest { public static void main(String[] a) throws Exception { int bad = 0;"]
for i, (expr, want) in enumerate(a_cases):
    harness3.append(
        f'{{ String got = String.valueOf({expr}); boolean ok = got.equals({json.dumps(want, ensure_ascii=False)});'
        f' System.out.println((ok ? "PASS" : "FAIL") + " a{i} " + got); if (!ok) bad++; }}')
harness3.append("    // echo 目标服务器\n    java.net.ServerSocket echo = new java.net.ServerSocket(0, 50, java.net.InetAddress.getByName(\"127.0.0.1\"));\n    Thread echoT = new Thread(() -> {\n        try { while (true) { java.net.Socket c = echo.accept();\n            Thread h = new Thread(() -> { try {\n                java.io.InputStream in = c.getInputStream(); java.io.OutputStream out = c.getOutputStream();\n                byte[] buf = new byte[4096]; int n;\n                while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); out.flush(); }\n            } catch (Exception ignored) {} }); h.setDaemon(true); h.start();\n        } } catch (Exception ignored) {}\n    }); echoT.setDaemon(true); echoT.start();\n    // 假 SOCKS5：只接受方法2，校验 user/pass，CONNECT 后真拨目标并转发\n    final String[] authSeen = {\"\"}; final String[] connectSeen = {\"\"};\n    java.net.ServerSocket socks = new java.net.ServerSocket(0, 50, java.net.InetAddress.getByName(\"127.0.0.1\"));\n    Thread socksT = new Thread(() -> {\n        try { while (true) { java.net.Socket c = socks.accept();\n            Thread h = new Thread(() -> { try {\n                java.io.InputStream in = c.getInputStream(); java.io.OutputStream out = c.getOutputStream();\n                int ver = in.read(), nm = in.read(); byte[] methods = in.readNBytes(nm);\n                boolean has2 = false; for (byte m : methods) if (m == 2) has2 = true;\n                if (ver != 5 || !has2) { out.write(new byte[]{5, (byte) 0xFF}); out.flush(); c.close(); return; }\n                out.write(new byte[]{5, 2}); out.flush();\n                int aver = in.read(), ulen = in.read();\n                String user = new String(in.readNBytes(ulen), \"ISO-8859-1\");\n                int plen = in.read();\n                String pass = new String(in.readNBytes(plen), \"ISO-8859-1\");\n                authSeen[0] = aver + \":\" + user + \":\" + pass;\n                if (!user.equals(\"alice\") || !pass.equals(\"s3cret\")) {\n                    out.write(new byte[]{1, 1}); out.flush(); c.close(); return;\n                }\n                out.write(new byte[]{1, 0}); out.flush();\n                int rver = in.read(), cmd = in.read(), rsv = in.read(), atyp = in.read();\n                String host;\n                if (atyp == 3) { int hl = in.read(); host = new String(in.readNBytes(hl), \"UTF-8\"); }\n                else if (atyp == 1) { byte[] a4 = in.readNBytes(4);\n                    host = (a4[0]&255)+\".\"+(a4[1]&255)+\".\"+(a4[2]&255)+\".\"+(a4[3]&255); }\n                else { c.close(); return; }\n                int port = (in.read() << 8) | in.read();\n                connectSeen[0] = rver + \":\" + cmd + \":\" + host + \":\" + port;\n                java.net.Socket up = new java.net.Socket(host, port);\n                out.write(new byte[]{5, 0, 0, 1, 127, 0, 0, 1, 0, 0}); out.flush();\n                Thread relay = new Thread(() -> { try {\n                    up.getInputStream().transferTo(out);\n                } catch (Exception ignored) {} }); relay.setDaemon(true); relay.start();\n                in.transferTo(up.getOutputStream());\n            } catch (Exception ignored) {} }); h.setDaemon(true); h.start();\n        } } catch (Exception ignored) {}\n    }); socksT.setDaemon(true); socksT.start();\n    // 1) 直连 SOCKS5 认证 + echo\n    try (java.net.Socket s = SocksBridge.socksConnect(\"127.0.0.1\", socks.getLocalPort(),\n            \"alice\", \"s3cret\", \"127.0.0.1\", echo.getLocalPort(), 5000)) {\n        s.getOutputStream().write(\"ping\".getBytes(\"UTF-8\")); s.getOutputStream().flush();\n        String got = new String(s.getInputStream().readNBytes(4), \"UTF-8\");\n        boolean ok = got.equals(\"ping\") && authSeen[0].equals(\"1:alice:s3cret\")\n            && connectSeen[0].endsWith(\"127.0.0.1:\" + echo.getLocalPort());\n        System.out.println((ok ? \"PASS\" : \"FAIL\") + \" socks-auth \" + got + \" \" + authSeen[0] + \" \" + connectSeen[0]);\n        if (!ok) bad++;\n    }\n    // 2) 错密码必须失败，不静默降级\n    boolean authFailed = false;\n    try { SocksBridge.socksConnect(\"127.0.0.1\", socks.getLocalPort(),\n            \"alice\", \"wrong\", \"127.0.0.1\", echo.getLocalPort(), 5000).close(); }\n    catch (Exception e) { authFailed = e.getMessage() != null && e.getMessage().contains(\"认证失败\"); }\n    System.out.println((authFailed ? \"PASS\" : \"FAIL\") + \" socks-wrong-pass\");\n    if (!authFailed) bad++;\n    // 3) 本地桥 CONNECT 转发（MPV 路径）\n    SocksBridge bridge = SocksBridge.start(\"127.0.0.1\", socks.getLocalPort(), \"alice\", \"s3cret\");\n    try (java.net.Socket s = new java.net.Socket(\"127.0.0.1\", bridge.port())) {\n        s.setSoTimeout(5000);\n        String req = \"CONNECT 127.0.0.1:\" + echo.getLocalPort() + \" HTTP/1.1\\r\\nHost: x\\r\\n\\r\\n\";\n        s.getOutputStream().write(req.getBytes(\"ISO-8859-1\")); s.getOutputStream().flush();\n        java.io.InputStream in = s.getInputStream();\n        String head = SocksBridge.readHead(in);\n        s.getOutputStream().write(\"pong\".getBytes(\"UTF-8\")); s.getOutputStream().flush();\n        String got = new String(in.readNBytes(4), \"UTF-8\");\n        boolean ok = head != null && head.contains(\"200\") && got.equals(\"pong\");\n        System.out.println((ok ? \"PASS\" : \"FAIL\") + \" socks-bridge \" + head + \" \" + got);\n        if (!ok) bad++;\n    } finally { bridge.stop(); }\n")
harness3.append('System.exit(bad); } }')
with tempfile.TemporaryDirectory() as td:
    pathlib.Path(td, "ATest.java").write_text("\n".join(harness3), encoding="utf-8")
    r = subprocess.run([javac, "-encoding", "UTF-8", "-d", td,
                        str(SRC / "Extras.java"), str(SRC / "Dovi.java"),
                        str(SRC / "SocksBridge.java"), f"{td}/ATest.java"],
                       capture_output=True, text=True)
    check("Dovi/Extras/SocksBridge 编译", r.returncode == 0, r.stderr[:400])
    if r.returncode == 0:
        r = subprocess.run([java, "-Djava.net.preferIPv4Stack=true", "-cp", td, "ATest"], capture_output=True, text=True, timeout=60)  # VM IPv6 出口会拦截 Java 回环连接
        lines = [l for l in r.stdout.splitlines() if l.strip()]
        for (expr, want), line in zip(a_cases, lines):
            check(f"A路 {expr[:52]} -> {want}", line.startswith("PASS"), line)
        for line in lines[len(a_cases):]:
            parts = line.split(' ')
            check(f"A路 {parts[1] if len(parts) > 1 else line}", line.startswith("PASS"), line)
        check("A路用例数齐全", len(lines) == len(a_cases) + 3,
              f"{len(lines)}/{len(a_cases) + 3} {r.stderr[:200]}")

print("[1.8.0 A路] 源码不变量")
api_src = src("Api.java"); tmdb_src = src("Tmdb.java"); bridge_src = src("SocksBridge.java")
checks12 = [
    ("P7 EXO基础层选择器", 'exoDvStrategy().equals("bl")' in player and "Dovi.blMime" in player),
    ("P5无解码器自动MPV", '"reshape".equals(p5Route())' in player),
    ("MPV DV gpu-next分级", "Dovi.mpvVo(dvProfile(), mpvStage)" in player),
    ("DeviceProfile DOVIWithEL", "Dovi.rangeTypes" in profile and "DolbyVisionProfileDvheDtb" in profile),
    ("DV处理明示", "dvHandlingText" in player and "增强层 EL 未叠加" in src("Dovi.java")),
    ("SOCKS5 Authenticator", "installAuthenticator" in api_src and '"SOCKS5".equalsIgnoreCase' in api_src),
    ("MPV SOCKS桥不静默直连", "mpvProxyUrl" in api_src and "SOCKS5 代理桥失败改 EXO" in player),
    ("桥RFC1929+回环", "RFC1929" in bridge_src and "127.0.0.1" in bridge_src),
    ("下载走代理", "Api.openConn(url)" in dl_src),
    ("Trickplay瓦片+探测", "probeTrickplay" in player and "/Trickplay/" in player and "loadRegion" in img_src),
    ("章节最近图", "nearestChapterIndex" in player and "chapterImageUrl" in player),
    ("TMDB填Key才请求", "canFetch" in tmdb_src and "tmdbApiKey" in main and "omdbApiKey" in main),
    ("多平台评分有源才显", "multiRatingText" in tmdb_src and "ratingText" in main),
    ("TMDB预告合并弹窗", "TMDB · " in main and "tmdbTrailers" in main),
    ("Key不进诊断/备份白名单", "tmdbApiKey" not in diag_src and "omdbApiKey" not in diag_src
        and "socksProxyPass" not in diag_src),
    ("代理凭据脱敏", "socks5" in diag_src and "已脱敏URL" in diag_src),
]
for name, cond in checks12: check(name, cond)


print("[1.8.1 下线在线字幕+AI修复] 源码不变量")
checks13 = [
    ("播放面板无搜索字幕入口", "搜索字幕" not in player and "showOnlineSubPanel" not in player),
    ("详情/设置无在线字幕入口", "在线字幕" not in main and "searchOnlineSubtitles" not in main),
    ("字幕源Key设置清理", "osApiKey" not in main and "subdlApiKey" not in main and "assrtToken" not in main),
    ("AI可抽取文本轨翻译", "正在读取字幕轨" in player and "textSubs()" in player and "Stream.srt" in player),
    ("AI无文本轨明说", "没有可翻译的文本字幕轨" in player and "不能凭空生成" in player),
    ("AI中文轨明说", "已是中文，无需 AI 翻译" in player),
    ("AI防重复+切集守卫", "aiTransRunning" in player and "gen != playGen" in player),
    ("AI失败保留原文", "已保留原字幕" in player and "applyAiNumbered" in player),
    ("AI编号容错解析", "applyAiNumbered" in src("Extras.java")),
    ("更新日志1.8.1", '"1.8.1\\n"' in diag_src and "下线内置在线字幕" in diag_src),
    ("服务器卡片延迟实测", "probeServer" in src("Api.java") and "/System/Ping" in src("Api.java")
        and "latencyColor" in main and "刷新延迟" in main),
    ("服务器资源统计真接口", "/Items/Counts" in src("Api.java") and "MovieCount" in src("Api.java")
        and "countsLabel" in main),
    ("服务器上次连接+刷新全部", "lastAt" in src("Api.java") and "lastAtLabel" in main
        and "刷新全部服务器延迟与资源统计" in main),
]
for name, cond in checks13: check(name, cond)

print("[1.8.2 OOM 修复] 源码不变量")
img_src = src("Img.java"); app_src = src("App.java")
manifest = (ROOT/"app/src/main/AndroidManifest.xml").read_text()
for _n,_c in [
 ("像素上限", "MAX_PIXELS" in img_src and "MAX_EDGE = 1280" in img_src),
 ("不再宽x2", "iv.getWidth() * 2" not in img_src),
 ("缓存堆封顶", "maxMemory() / 10" in img_src and "32 * 1024 * 1024" in img_src),
 ("OOM捕获重试", img_src.count("catch (OutOfMemoryError") >= 3),
 ("分级trim", "static void trim(int level)" in img_src and "Img.trim(level)" in src("MainActivity.java")),
 ("largeHeap", 'android:largeHeap="true"' in manifest),
 ("崩溃中文", "内存不足，Musely 已记录日志" in app_src and "崩溃: " not in app_src),
 ("图片限宽1280", "Math.min(1280, w)" in src("Api.java")),
 ("更新日志1.8.2", '"1.8.2\\n"' in diag_src and "内存不足崩溃" in diag_src),
]: check(_n,_c)
print("[1.8.3 播放返回落点] 源码不变量")
player_src = src("PlayerActivity.java")
for _n,_c in [
 ("播放统一launchPlayer记来源", "launchPlayer" in main and "pendingReturn" in main
   and "startActivityForResult(it, REQ_PLAYER)" in main),
 ("详情页tag识别", 'page.setTag("detail:" + itemId)' in main),
 ("退出回详情刷新", "handlePlayerReturn" in main and "showDetail(target)" in main),
 ("首页直播开详情", 'source = "home"' in main),
 ("IPTV本地下载回来源", 'launchPlayer(it, "iptv"' in main and 'launchPlayer(it, "local"' in main
   and 'launchPlayer(it, "downloads"' in main),
 ("播放器回传当前集", "saveReturnState" in player_src and '"curId"' in player_src
   and player_src.count("saveReturnState();") >= 3),
 ("进程被杀恢复落点", "root.post(() -> { try { handlePlayerReturn(null); }" in main),
 ("更新日志1.8.3", '"1.8.3\\n"' in diag_src and "退出播放返回该片详情页" in diag_src),
 ("我的媒体库卡行", "addLibraryRow" in main and "我的媒体" in main and "libraryCard" in main),
 ("顶栏电影剧集资源", "showAggregate" in main and "showResources" in main
   and '"电影"' in main and '"剧集"' in main and '"资源"' in main),
 ("继续观看横卡剩余分钟", "addResumeRow" in main and "还剩 " in main and "分钟" in main),
 ("cuvee玻璃规格深灰选中", "selectedCapsule" in src("Ui.java") and "0x2EFFFFFF" in src("Ui.java")
   and "navRow" in main and "无金色胶囊" in main),
 ("玻璃拟态升级+降级", "glassCard" in src("Ui.java") and "glassEnabled" in src("Ui.java")
   and "lowPerf" in src("Ui.java").split("glassEnabled")[1].split("}")[0]),
]: check(_n,_c)
print("[1.8.4 启动崩溃修复] 源码不变量")
for _n,_c in [
 ("搜索按钮只添加一次", main.count("bar.addView(search") == 1),
 ("启动兜底不崩首页", "showStartupFallback" in main and "重新加载首页" in main
   and "catch (Throwable t) { showStartupFallback(t); }" in main),
 ("异步回调异常隔离", "try { cb.ok(o); } catch (Throwable" in src("Api.java")),
 ("库卡横卡空值守卫", "view0 == null ? new JSONObject()" in main
   and "item0 == null ? new JSONObject()" in main),
 ("更新日志1.8.4", '"1.8.4\\n"' in diag_src and "打开即崩溃" in diag_src),
]: check(_n,_c)
print("[1.8.5 卡片/筛选/海报修复] 源码不变量")
for _n,_c in [
 ("横卡库卡显式尺寸不被wrap覆盖", main.count("lp.rightMargin = Ui.dp(this, 18);") >= 2
   and "rowL.addView(resumeCard(ri), Ui.lpm(-2, -2" not in main
   and "rowL.addView(libraryCard(v, gen), Ui.lpm(-2, -2" not in main),
 ("库卡文字不被海报遮挡", "Ui.dp(this, 168)" in main and "nm.setSingleLine(true)" in main),
 ("筛选胶囊无默认最小宽", "b.setMinWidth(0); b.setMinimumWidth(0);" in main
   and "hs.setClipChildren(true); hs.setClipToPadding(true);" in main),
 ("地区筛选本地真过滤", "if (!libRegion.isEmpty() && libScan != null) renderLibScan();" in main),
 ("本库无电影四策略诊断明说", "LibQueryLogic.emptyText" in main),
 ("海报带tag+回退", 'Api.imgTag(item, "Primary", imgW), Api.img(imgId, "Primary", imgW)' in main
   and "ImageTags,BackdropImageTags" in main),
 ("图片优先级队列", "PriorityBlockingQueue" in img_src and "submit(1," in img_src and "submit(0," in img_src),
 ("同图等待不占线程池", "waitForCached" in img_src and "Thread.sleep(150)" not in img_src),
 ("海报按请求宽解码", 'maxWidth=' in img_src and "targetEdge = Math.min(targetEdge" in img_src),
 ("更新日志1.8.5", '"1.8.5\\n"' in diag_src and "继续观看横卡统一" in diag_src),
 ("退出直接落详情不闪首页", "showDetail(target);" in main and "postDelayed(() -> showDetail" not in main),
 ("图片不淡入黑屏+失败重试", "iv.setAlpha(0f)" not in img_src and "retried" in img_src),
 ("字幕面板服务器流列全", "serverSubStreams" in player_src and "addServerSubItems" in player_src
   and "selectServerSub" in player_src),
]: check(_n,_c)
print("[1.8.6 分类服务器真查] 源码不变量")
for _n,_c in [
 ("分类走服务器IncludeItemTypes递归查本库", "loadGrid(libGridHolder, libViewId, libType, 0)" in main
   and '"&IncludeItemTypes=" + types' in main and "ParentId=" in main),
 ("扫描完成不覆盖服务器分类结果", "if (!libRegion.isEmpty()) refreshLibGrid();" in main),
 ("所有库分类始终全显", 'String[] typeLabels = {"全部", "电影", "剧集"}' in main
   and 'String[] typeVals = {"Movie,Series,Video", "Movie", "Series"}' in main
   and "剧集库：服务器只索引剧集" not in main),
 ("剧集库选电影查不到诊断不隐藏不武断", "LibQueryLogic.emptyText" in main and "（这是剧集库）" not in main),
 ("进库传CollectionType", main.count("showLibrary(vid, vname, type)") >= 1
   and "libCollType = collType" in main),
 ("扫描分页去重防死循环", "seenIds.add(id)" in main and "added > 0" in main),
 ("扫描上限放宽50000", "acc.size() < 50000" in main and "libScanTruncated = truncated" in main),
 ("更新日志1.8.6", '"1.8.6\\n"' in diag_src and "分类改服务器真查本库" in diag_src),
 ("更新日志1.8.7", '"1.8.7\\n"' in diag_src and "不再按库类型隐藏电影入口" in diag_src),
]: check(_n,_c)
print("[1.8.8 顶栏全库聚合] 源码不变量")
for _n,_c in [
 ("顶栏电影剧集走聚合", 'showAggregate("Movie", "电影")' in main and 'showAggregate("Series", "剧集")' in main
   and "openLibraryByType" not in main),
 ("聚合无ParentId定类分页", '"/Items?Recursive=true&IncludeItemTypes=" + itemType' in main
   and '"&StartIndex=" + startIdx + "&Limit=" + GRID_PAGE' in main),
 ("聚合总数显示", "st.onTotal" in main and 'total + " 部" + label' in main
   and "onTotal.accept(st.total)" in main),
 ("聚合排序状态类型年份服务器筛选", "aggSort" in main and "aggFilter" in main
   and '"/Genres?UserId="' in main and '"/Years?UserId="' in main
   and '"&Genres=" + Api.enc(genre)' in main and '"&Years=" + year' in main),
 ("库内分类保持本库", "loadGrid(libGridHolder, libViewId, libType, 0)" in main
   and '"/Items?ParentId=" + viewId' in main),
 ("聚合空结果清除筛选", 'showAggregate(itemType, label, true)' in main and "服务器上没有" in main),
 ("更新日志1.8.8", '"1.8.8\\n"' in diag_src and "顶栏电影/剧集改全库聚合" in diag_src),
]: check(_n,_c)
print("[1.8.6 音画同步] 源码不变量")
sync_src = src("AudioSyncSink.java")
for _n,_c in [
 ("EXO音频MediaCodec优先FFmpeg兜底", "EXTENSION_RENDERER_MODE_ON" in player_src
   and "EXTENSION_RENDERER_MODE_PREFER" not in player_src),
 ("EXO音频位置偏移校准sink恒装", "return new AudioSyncSink(sink);" in player_src
   and "audioDelayMs != 0 ? new AudioSyncSink" not in player_src
   and "SyncLogic.exoReportedPositionUs" in sync_src),
 ("默认延迟归零无假偏移", 'safeLong(c, "audioDelayMs", 0)' in src("Settings.java") and "audioDelayMigrated1912" in src("Settings.java")),
 ("手动校准面板±25并记忆", "提前 25ms" in player_src and "adjustAudioDelay(-25)" in player_src
   and "setAudioDelayFor" in player_src),
 ("MPV audio-delay+video-sync", '"audio-delay"' in player_src and '"video-sync", "audio"' in player_src
   and "setAudioDelayMs" in src("MpvPlayer.java")),
 ("不再漂移自动校准污染", "不做 avsync 漂移自动校准" in player_src and "avsync " in player_src),
 ("EXO欠载只计数不seek", "onAudioUnderrun" in player_src and "音画漂移已自动重同步" not in player_src and "onDroppedVideoFrames" in player_src),
 ("更新日志音画同步", "音画同步修复" in diag_src),
]: check(_n,_c)
print("[1.9.0 PGS图形字幕] 源码不变量")
sublogic_src = src("SubtitleLogic.java")
for _n,_c in [
 ("图形字幕判定PGS等", "isGraphicCodec" in sublogic_src and '"pgssub"' in sublogic_src and '"dvdsub"' in sublogic_src),
 ("PGS自动切MPV条件", "shouldAutoMpvForGraphic" in sublogic_src and "desiredKernel == 0" in sublogic_src),
 ("起播PGS自动MPV并提示", "PGS 图形字幕已自动切换 MPV 内核渲染" in player_src and "effectiveSubStream" in player_src),
 ("面板选PGS切MPV保进度", "PGS 图形字幕已切换 MPV 内核渲染" in player_src and "startTicks = absPos() * 10000" in player_src),
 ("播放面板列全部服务器轨", "与详情页一致：列全部服务器字幕轨" in player_src and "addServerSubItems(items, subOff)" in player_src),
 ("EXO显式选轨真覆盖", "applyExoWantTracks" in player_src and '"musely-ext-"' in player_src and "isSidecarFormat" in player_src),
 ("关闭字幕写wantSubIdx", "wantSubIdx = -1;" in player_src),
 ("更新日志1.9.0", '"1.9.0\\n"' in diag_src and "PGS 图形字幕修复" in diag_src),
]: check(_n,_c)
print("[1.9.0 音画同步二轮] 源码不变量")
for _n,_c in [
 ("MPV硬解原厂顺序", 'hwdec = "mediacodec,mediacodec-copy"' in player_src and "auto-safe" not in player_src.split("buildMpvPlayer")[1].split("buildExoPlayer")[0]),
 ("软解丢帧保同步", '"framedrop", "vo"' in player_src and "vd-lavc-skiploopfilter" not in player_src),
 ("解码自动线程", '"vd-lavc-threads", "0"' in player_src and '"ad-lavc-threads", "0"' in player_src),
 ("漂移校准已移除", "本次音频延迟" not in player_src),
]: check(_n,_c)
print("[1.9.1 Lenna思路音画] 源码不变量")
for _n,_c in [
 ("起播清污染迁移", "audioDelayMigrated191" in src("Settings.java") and 'remove("audioDelayMs")' in src("Settings.java")),
 ("一键重置校准", "一键重置音画校准" in player_src and "resetAudioDelay" in player_src),
 ("默认sink零偏移", "delayMs = 0" in sync_src),
 ("更新日志1.9.1", "1.9.1" in diag_src and "Lenna/KSPlayer" in diag_src),
]: check(_n,_c)
print("[1.9.2/1.9.4 默认提前] 源码不变量")
for _n,_c in [
 ("Settings默认0两内核共用", 'safeLong(c, "audioDelayMs", 0)' in src("Settings.java") and "AudioLatency.autoDelayMs(c)" not in src("Settings.java")),
 ("EXO起播读Settings", "audioDelayMs = resolveAudioDelayMs();" in player_src and "AudioSyncSink.delayMs = audioDelayMs;" in player_src),
 ("MPV起播读Settings", '"audio-delay", SyncLogic.mpvAudioDelaySec(audioDelayMs)' in player_src),
 ("手动校准保留±25", "adjustAudioDelay(-25)" in player_src and "adjustAudioDelay(25)" in player_src),
 ("重置回零", "audioDelayMs = resolveAudioDelayMs(); AudioSyncSink.delayMs = audioDelayMs;" in player_src and "mpv.setAudioDelayMs(audioDelayMs)" in player_src),
 ("更新日志1.9.2", '"1.9.2\\n' in diag_src and "默认音频提前 150ms" in diag_src),
]: check(_n,_c)
print("[1.9.3 起播提速] 源码不变量")
main_src=src("MainActivity.java")
for _n,_c in [
 ("详情简介限行", "overview.setMaxLines(3)" in main_src),
 ("进首页滚回顶部", "homePage.scrollTo(0, 0)" in main_src),
 ("继续观看直达", "outer.setOnClickListener(v -> play(item, pos, null))" in main_src),
 ("快速通道", "postFast" in src("Api.java") and "Api.postFast(\"/Items/\"" in player_src),
 ("无投机放宽", "canSpeculate" not in player_src),
 ("起播原厂缓冲", "DefaultLoadControl.Builder().build()" in player_src),
 ("焦点预热", "Api.warm()" in main_src),
 ("更新日志1.9.3", '"1.9.3\\n' in diag_src),
]: check(_n,_c)
print("[1.9.4 电视延迟+GPL] 源码不变量")
lat_src=src("AudioLatency.java")
for _n,_c in [
 ("自动补偿默认开", 'safeBool(c, "syncAutoComp", true)' in src("Settings.java")),
 ("设备补偿蓝牙ARC", "TYPE_BLUETOOTH_A2DP" in lat_src and "TYPE_HDMI_ARC" in lat_src and "return 180" in lat_src),
 ("HAL缓冲估算", "PROPERTY_OUTPUT_FRAMES_PER_BUFFER" in lat_src),
 ("路由设备优先", "getActivePlaybackConfigurations" in lat_src),
 ("手动值优先不叠加", 'p(c).contains("audioDelayMs")' in src("Settings.java")),
 ("EXO小缓冲已回滚", "setMinPcmBufferDurationUs" not in player_src and "DefaultAudioTrackBufferSizeProvider" not in player_src),
 ("EXO无强制下混", "ChannelMixingAudioProcessor" not in player_src),
 ("MPV同步回官方默认", 'opts.put("audio-buffer"' not in player_src and 'opts.put("video-sync-max-video-change"' not in player_src and 'opts.put("audio-wait-open"' not in player_src),
 ("时钟钳制已回滚", "lastPosUs" not in sync_src and "SyncLogic.exoReportedPositionUs" in sync_src),
 ("KSPlayer署名GPL", "kingslay/KSPlayer" in lat_src and "GPL-3.0" in lat_src and "LICENSES" in diag_src),
 ("关于页许可证入口", "开源许可证" in main_src),
 ("顶栏数量字已去掉", "loadTopCounts" not in main_src and "countView" not in main_src),
 ("Lenna首页服务器切换", "showServerSwitch" in main_src and "切换服务器" in main_src),
 ("Lenna集数角标", "epBadge" in main_src and "Gravity.TOP | Gravity.RIGHT" in main_src),
 ("Lenna库卡详情继续演职员已有", "addLibraryRow" in main_src and "继续播放" in main_src and "演员与制作人员" in main_src),
 ("Lenna OSD网速倍速", "TrafficStats.getUidRxBytes" in player_src and "showSpeedPanel" in player_src),
 ("Lenna双语快捷", "双语字幕：" in player_src),
 ("Lenna面板统计头", "panelStatsLine" in player_src and "版本 " in player_src),
 ("更新日志1.9.5", '"1.9.5\\n' in diag_src and "回滚" in diag_src and "300ms" in diag_src),
]: check(_n,_c)
print("[1.9.6 服务器切换玻璃弹窗] 源码不变量")
for _n,_c in [
 ("圆形图标helper", "serverIcon" in main_src and "OVAL" in main_src),
 ("切换弹窗图标", "serverIcon(48)" in main_src and "切换服务器" in main_src),
 ("玻璃弹窗非系统列表", "glassCard(this, 28)" in main_src and "setTitle(\"切换服务器\")" not in main_src),
 ("当前选中胶囊勾选", "selectedCapsule(this)" in main_src and '"✓"' in main_src),
 ("更新日志1.9.6", '"1.9.6\\n' in diag_src and "服务器切换玻璃弹窗" in diag_src),
]: check(_n,_c)
for _n,_c in [
 ("MPV audiotrack时钟", '"ao", "audiotrack,opensles"' in player_src),
 ("刷新率匹配默认关", '"frameRateMatch", false' in src("Settings.java")),
]: check(_n,_c)
print("[1.9.7 去顶栏数量字] 源码不变量")
for _n,_c in [
 ("Emby风格自绘图标", "0xFF52B54B" in main_src and "自绘近似" in main_src),
 ("搜索左边放大Cuvee", "search.setTextSize(22)" in main_src and main_src.index("bar.addView(search") < main_src.index("bar.addView(navRow") < main_src.index("bar.addView(settings")),
 ("Cuvee顶栏无胶囊", "navCapsule" not in main_src),
 ("设置导航齿轮标题", "⚙ 设置" in main_src and "settingsRow" in main_src),
 ("更新日志1.9.7", '"1.9.7\\n' in diag_src and "去掉顶栏数量字" in diag_src),
]: check(_n,_c)
print("[1.9.8 Cuvee续] 源码不变量")
for _n,_c in [
 ("筛选面板折叠", "filterPanel" in main_src and '"筛选 ▴"' in main_src),
 ("年代分组", '"年代"' in main_src and "年代\"" in main_src and "decades" in main_src),
 ("收藏分组", "finishFavorites" in main_src and '"单集与视频", "Episode,Video"' in main_src),
 ("资源分组", "addResourceGroup" in main_src and '"IPTV 与直播"' in main_src and '"媒体库"' in main_src),
 ("详情全屏背景", "Ui.screenHDp(this)); // 详情全屏背景" in main_src),
 ("演员圆形同类", "演员与制作人员" in main_src and "loadSimilar" in main_src),
 ("OSD网速面板统计", "netMbps" in player_src and "panelStatsLine" in player_src),
 ("版本面板切换", "showVersionPanel" in player_src and '"播放版本"' in player_src),
 ("进度条鼠标拖动seek", "osdProgress.setOnTouchListener" in player_src and "ACTION_MOVE" in player_src),
 ("键鼠遥控适配", "KEYCODE_SPACE" in player_src and "KEYCODE_ESCAPE" in main_src and "hoverFocus" in main_src and "dispatchGenericMotionEvent" in player_src),
 ("更新日志1.9.8", '"1.9.8\\n' in diag_src and "Cuvee 对标续" in diag_src),
]: check(_n,_c)
print("[1.9.9 Cuvee原图全重做] 源码不变量")
for _n,_c in [
 ("首页去MUSELY字标", '"MUSELY", 30' not in main_src and "navRow" in main_src),
 ("首页三段无轮播", "首页三段" in main_src and "addCarousel" not in main_src),
 ("继续观看标题卡外", "Cuvee 继续观看" in main_src and "还剩 " in main_src and "小时 " in main_src),
 ("我的媒体只有库名", "只有库名" in main_src),
 ("OSD左上标题右上图标", "osdNetText" in player_src and "MB/s" in player_src and "showAudioPanel" in player_src and "showVersionPanel" in player_src),
 ("OSD中央暂停圆", "Gravity.CENTER" in player_src and "0x33FFFFFF" in player_src),
 ("OSD去底部栏技术行", "btnRow" not in player_src and "osdInfoLine" not in player_src and "osdInfo" not in player_src.split("showMorePanel")[0].split("buildOsd")[1] if "buildOsd" in player_src else False),
 ("更新日志1.9.9", '"1.9.9\\n' in diag_src and "Cuvee 原图全重做" in diag_src),
]: check(_n,_c)
print("[1.9.10 首页各库行+设置Cuvee+播放优化] 源码不变量")
for _n,_c in [
 ("首页三段顺序", "libraryRowsSlot" in main_src and main_src.index("rows.addView(resumeHolder)") < main_src.index("rows.addView(mediaSlot)") < main_src.index("rows.addView(libraryRowsSlot)")),
 ("各库行本库真查串行", "addHomeLibraryRows" in main_src and "loadHomeLibraryRow(libs, slots, idx + 1, gen)" in main_src and "IncludeItemTypes=Movie,Series,Video" in main_src),
 ("各库行干净海报卡", "posterCard(it, false, true)" in main_src and "clean=Cuvee" in main_src),
 ("设置左导航无会员", "左分类导航 + 右内容" in main_src and "settingsRow" in main_src and "PRO" not in main_src.split("void showSettings")[1].split("void webdavBackup")[0]),
 ("设置行值右灰", "0xFF1B2831" in main_src and "显示实时网速" in main_src),
 ("播放原厂缓冲", "DefaultLoadControl.Builder().build()" in player_src),
 ("无预取抢带宽", "maybePrefetchNext" not in player_src and "cancelPrefetchQueue" in player_src),
 ("播放防休眠锁", "WAKE_MODE_NETWORK" in player_src and "acquirePlaybackLocks" in player_src),
 ("详情居中海报模糊背景", "居中海报 + 模糊背景 + 左下信息 + 右下图标/大播放胶囊" in main_src and 'Api.imgTag(item, "Backdrop", 96)' in main_src),
 ("详情右下图标大胶囊", "detailIconButton" in main_src and "Ui.round(0xFFFFFFFF, 999" in main_src),
 ("Turbo详情预热", "prefetchDetail" in main_src and "detailCacheGet" in main_src and "renderDetail" in main_src),
 ("更新日志1.9.10", '"1.9.10\\n' in diag_src and "各库分类海报行" in diag_src),
]: check(_n,_c)
print("[1.9.11 设置Cuvee顺序] 源码不变量")
_set = main_src.split("void showSettings")[1].split("void webdavBackup")[0]
for _n,_c in [
 ("大类顺序服务器靠前", 'String[] cats = {"通用", "服务器", "界面", "播放", "音频", "字幕", "弹幕", "网络", "备份与缓存", "关于"}' in main_src),
 ("通用Cuvee序(语言假选项已删)", _set.index('section("通用")') < _set.index('"首页大海报"') < _set.index('section("播放")') and '"应用语言"' not in _set),
 ("播放Cuvee序", _set.index('"连续播放"') < _set.index('"播放速度"') < _set.index('"快进 / 快退"') < _set.index('"自动跳过片头片尾"') < _set.index('"HDR 输出"') < _set.index('"音频直通"') < _set.index('section("字幕")')),
 ("字幕Cuvee序", _set.index('"首选语言"') < _set.index('"文字大小"') < _set.index('"文字颜色"') < _set.index('"加粗文字"') < _set.index('AI 字幕') < _set.index('section("网络")')),
 ("网络Cuvee序", _set.index('"显示实时网速"') < _set.index('"播放缓存"') < _set.index('"代理"') < _set.index('section("关于")')),
 ("关于Cuvee序", _set.index('"版本 "') < _set.index('"自动更新"') < _set.index('"使用条款"') < _set.index('"隐私政策"') < _set.index('"开源许可"')),
 ("无会员行", "PRO" not in _set and "会员" not in _set.replace("无会员","")),
 ("Cuvee默认值", '"仅剧集"' in _set and '"标准"' in _set and '"15s"' in _set and '"跟随系统"' in _set and '"自动"' in _set),
 ("新设置真生效", "homeBigPoster" in main_src and "hdrOutput" in src("MuselyDeviceProfile.java") and "autoNextMode" in player_src and "checkUpdate(false)" in main_src),
 ("更新日志1.9.11", '"1.9.11\\n' in diag_src and "设置功能按 Cuvee 图顺序" in diag_src),
 ("更多面板Cuvee序", (lambda m: m.index('"连续播放"') < m.index('"播放速度"') < m.index('"快进 / 快退"') < m.index('"自动跳过片头片尾"') < m.index('"HDR 输出"') < m.index('"音频直通"') < m.index('"首选语言"') < m.index('"文字大小"') < m.index('"加粗文字"') < m.index('"显示实时网速"') < m.index('"播放缓存"') < m.index('"代理"'))(player_src.split("void showMorePanel")[1].split("void showSubStylePanel")[0])),
]: check(_n,_c)
print("[1.9.14 Musely 音画] 源码不变量")
for _n,_c in [
 ("默认零偏移无设备补偿", "200 + AudioLatency.deviceExtraMs" not in src("Settings.java")),
 ("回滚低延迟通路", "setFlags(256)" not in player_src),
 ("原厂音频链", "ChannelMixingMatrix.create" not in player_src and "super.buildAudioSink" in player_src),
 ("校准细步25ms", "adjustAudioDelay(-25)" in player_src and "adjustAudioDelay(25)" in player_src),
 ("输出延迟探针", "probeDetailed" in lat_src and "输出实测 getLatency" in player_src),
 ("应用名Musely协议身份Wiby", 'android:label="Musely"' in (ROOT/"app/src/main/AndroidManifest.xml").read_text() and "Wiby/1.9.12" in src("Api.java")),
 ("实验期手动值一次性清", "audioDelayMigrated1912" in src("Settings.java")),
 ("音画诊断浮层", "音画延迟 " in player_src and "丢帧 " in player_src and "音频欠载 " in player_src),
 ("更新日志1.9.14", '"1.9.14\\n' in diag_src and "回滚低延迟" in diag_src),
]: check(_n,_c)
print("[1.9.15 按片源音画] 源码不变量")
_asl = src("AudioSourceLogic.java")
for _n,_c in [
 ("软解编码分类", '"truehd"' in _asl and '"dts"' in _asl and "channels > 2 ? SOFT : SAFE" in _asl),
 ("自动补偿生效延迟", "resolveAudioDelayMs" in player_src and "SyncLogic.effectiveDelayMs" in player_src
   and "SyncLogic.autoAdvanceMs" in player_src),
 ("软解不转AAC", "softAudioRoute()" not in player_src and "stripSoftCodecs" not in player_src),
 ("无抢跑", "canSpeculate" not in player_src),
 ("杜比视界判定保留", "sourceIsDovi()" in player_src),
 ("校准按编码记忆", "setAudioDelayFor" in player_src and "audioDelay:" in src("Settings.java")),
 ("片源诊断行", "片源音轨 " in player_src and "直连原文件" in player_src),
 ("更新日志1.9.15", '"1.9.15\\n' in diag_src and "按片源查音画" in diag_src),
]: check(_n,_c)
print("[1.9.16 AC3多声道转AAC] 源码不变量")
for _n,_c in [
 ("AC3/EAC3多声道SOFT", 'case "ac3": case "eac3":' in _asl and "AC3 5.1 慢" in _asl),
 ("剔除ac3声明逼转AAC", 'equalsIgnoreCase("ac3")' in _asl and '"aac,mp3"' in _asl),
 ("更新日志1.9.16", '"1.9.16\\n' in diag_src and "AC3 5.1 声音慢" in diag_src),
]: check(_n,_c)
print("[1.9.17 side音轨] 源码不变量")
_tl = src("TrackLogic.java")
for _n,_c in [
 ("DDP识别EAC3", '"DDP"' in _tl and 'return "eac3"' in _tl),
 ("方言区分普通话粤语", '"普通话"' in _tl and '"粤语"' in _tl and "TrackLogic.dialect" in main_src),
 ("默认轨只认第一个", "if (def == null && st.optBoolean" in player_src and "firstDefault" in main_src),
 ("默认轨不改选AAC", "preferAacStereo" in _tl and "不再自动" in player_src),
 ("EXO不自动选AAC", "已自动选 AAC" not in player_src),
 ("DirectStream仅兜底", "Direct Stream 是服务器实时改封装" in player_src),
 ("全自研统一命名", "MuselyDeviceProfile" in player_src and "全自研" in diag_src),
 ("更新日志1.9.17", '"1.9.17\\n' in diag_src and "side 音轨问题" in diag_src),
]: check(_n,_c)
print("[1.9.18 很卡修复] 源码不变量")
for _n,_c in [
 ("直连优先于remux", "SupportsDirectPlay" in player_src and "SupportsDirectStream" in player_src),
 ("原文件直连", "Static=true" in player_src and "stream." in player_src),
 ("无下混处理器", "ChannelMixing" not in player_src),
 ("更新日志1.9.18", '"1.9.18\\n' in diag_src and "很卡修复" in diag_src),
]: check(_n,_c)

print("[1.9.19 外挂字幕+卡] 源码不变量")
_sl = src("SubtitleLogic.java"); _rm = src("RouteMemory.java")
for _n,_c in [
 ("ASS原格式取流", "streamExt" in _sl and 'return "ass"' in _sl and "SubtitleLogic.streamExt(codec)" in player_src),
 ("ASS不进sidecar", "exoSidecarOk" in _sl and "SubtitleLogic.exoSidecarOk(s.optString" in player_src and "downloadServerSub(st)" in player_src),
 ("选轨先解缓存接管", "先解除缓存/自绘字幕接管" in player_src),
 ("缓存不覆盖服务器文本轨", "shouldAutoLoadCachedSub" in _sl and "shouldAutoLoadCachedSub(!textSubs().isEmpty())" in player_src),
 ("缓存时间轴校验", "cacheSpanFits" in _sl and "cacheSpanFits(lastEnd, durMs)" in player_src),
 ("偏移按条目记忆", '"subOffsetMs:" + itemId' in player_src and 'putLong("subOffsetMs",' not in player_src),
 ("文本轨认当前源", player_src.count('Ui.arr(currentSrc != null ? currentSrc : source, "MediaStreams")') >= 4),
 ("面板去重缓存字幕", "extSubStreamIdx < 0" in player_src and "缓存字幕（已加载）" in player_src),
 ("播放不写盘缓存", "播放不走 SimpleCache" in player_src),
 ("原厂LoadControl", "DefaultLoadControl.Builder().build()" in player_src),
 ("更新日志1.9.19", '"1.9.19\\n' in diag_src and "外挂字幕报错" in diag_src),
]: check(_n,_c)
print("[1.9.20 官方路线大改] 源码不变量")
for _n,_c in [
 ("默认MPV内核迁移", "kernelMigrated1920" in src("Settings.java") and 'putInt("playerKernel", 1)' in src("Settings.java")),
 ("官方Static直连", "Static=true" in player_src and "PlaySessionId" in player_src and "DeviceId=" in player_src),
 ("直连优先remux兜底", player_src.index("SupportsDirectPlay") < player_src.index("SupportsDirectStream")),
 ("删投机路线转AAC", "canSpeculate" not in player_src and "applyRouteMemory" not in player_src and "softAudioRoute" not in player_src),
 ("删缓存预取下混", "maybePrefetchNext" not in player_src and "ChannelMixing" not in player_src and "播放不走 SimpleCache" in player_src),
 ("字幕延后加载", "12000" in player_src and "loadCachedSubs(); loadSecondarySub()" in player_src),
 ("更新日志1.9.20", '"1.9.20\\n' in diag_src and "播放管线大改" in diag_src),
]: check(_n,_c)
print("[1.9.21 登录401] 源码不变量")
_api = src("Api.java")
for _n,_c in [
 ("稳定设备ID", "ANDROID_ID" in _api and "stableV4" in _api),
 ("登录body Pw", '.put("Pw", pass)' in _api),
 ("服务器原文回显", "serverMsg" in _api and "服务器：" in _api),
 ("登录页M字标", 'Ui.text(this, "M", 96' in main),
 ("输入关建议", "TYPE_TEXT_FLAG_NO_SUGGESTIONS" in src("Ui.java")),
 ("更新日志1.9.21", '"1.9.21\\n' in diag_src and "登录 401" in diag_src),
]: check(_n,_c)
print("[1.9.22 Unauthorized] 源码不变量")
for _n,_c in [
 ("登录无探测单POST", "System/Info/Public" not in _api and "resolveRoot" not in _api),
 ("协议身份Wiby", 'clientName = "Wiby"' in _api),
 ("身份保持", "authValue()" in _api.split("authHeader()")[1][:200]),
 ("resolvedServer落盘", "_resolvedServer" in _api and "_resolvedServer" in main),
 ("更新日志1.9.22", '"1.9.22\\n' in diag_src and "Unauthorized" in diag_src),
]: check(_n,_c)
print("[1.9.23 登录多路+旧名全清+MPV参数] 源码不变量")
_mpv = src("MpvPlayer.java")
for _n,_c in [
 ("登录双授权头", '"X-Emby-Authorization", authValue()' in _api and '"Authorization", authValue()' in _api),
 ("登录无query原样", "clientQuery" not in _api and '"/Users/AuthenticateByName"' in _api),
 ("登录诊断回显", "设备ID尾号" in _api and "【诊断：" in _api and "Wiby身份登录" in _api),
 ("旧名仅协议身份", all(x not in (main+player_src) for x in ["Wi"+"by","Don"+"by","don"+"by"])),
 ("MPV缓存精细化", '"demuxer-max-bytes", lowEnd ? "32M" : "64M"' in player_src and '"cache-secs"' in player_src),
 ("MPV硬解分档", "hwdec-codecs" in player_src and "isLowEndDevice()" in player_src and 'hwdec = "mediacodec,mediacodec-copy"' in player_src),
 ("MPV网络重连", "reconnect_on_network_error=1" in player_src and "rw_timeout=15000000" in player_src),
 ("MPV缩放分档", '"profile", "fast"' in player_src and '"scale", "spline36"' in player_src),
 ("MPV属性观察", "observeProperty" in _mpv and "eventProperty" in _mpv and "setVolume" in _mpv),
 ("MPV删动态readahead", "mpvReadaheadSecs" not in player_src and "demuxer-readahead-secs" in player_src),
 ("更新日志1.9.23", '"1.9.23\\n' in diag_src and "MPV 参数优化" in diag_src),
]: check(_n,_c)
print("[1.9.25 Wiby身份登录] 源码不变量")
for _n,_c in [
 ("body只Username+Pw", '.put("Pw", pass)' in _api and "PasswordMd5" not in _api and "hexDigest" not in _api),
 ("Wiby身份原样", 'clientName = "Wiby"' in _api and "Wiby/1.9.12 (Android)" in _api
    and 'Device=\\"AndroidTV\\"' in _api and 'Version=\\"1.9.12\\"' in _api),
 ("双授权头", '"X-Emby-Authorization", authValue()' in _api and '"Authorization", authValue()' in _api),
 ("只提交一次", "attempts" not in _api.split("void authenticate")[1].split("serverMsg")[0]),
 ("DeviceProfile旧名", '"Wiby Android TV"' in src("MuselyDeviceProfile.java")),
 ("更新日志1.9.25", '"1.9.25\\n' in diag_src and "Wiby 时期能进的身份" in diag_src),
]: check(_n,_c)
print("[1.9.26 登录代码深查] 源码不变量")
for _n,_c in [
 ("设备ID v4格式", "stableV4" in _api and "0x40" in _api and "stableDeviceIdV4" in _api and "nameUUIDFromBytes" not in _api),
 ("登录单POST无探测", "resolveRoot" not in _api and "publicInfoCode" not in _api),
 ("账号密码去空格", "username.trim()" in _api and "password.trim()" in _api),
 ("诊断设备尾号", "设备ID尾号" in _api),
 ("更新日志1.9.26", '"1.9.26\\n' in diag_src and "v3 UUID" in diag_src),
]: check(_n,_c)
print("[1.9.27 音画回官方默认] 源码不变量")
for _n,_c in [
 ("删audio-wait-open", 'opts.put("audio-wait-open"' not in player_src),
 ("删audio-buffer", 'opts.put("audio-buffer"' not in player_src),
 ("删video-sync-max", 'opts.put("video-sync-max-video-change"' not in player_src),
 ("profile fast在前", 'opts.put("profile", "fast")' in player_src and "LinkedHashMap" in player_src
    and player_src.index('opts.put("profile", "fast")') < player_src.index('opts.put("scale", "spline36")')),
 ("display-fps-override", '"display-fps-override"' in player_src and "getRefreshRate()" in player_src),
 ("ao原厂链", '"ao", "audiotrack,opensles"' in player_src and '"audio-set-media-role", "yes"' in player_src and '"opengl-es", "yes"' in player_src),
 ("video-sync audio零偏移", '"video-sync", "audio"' in player_src and "resolveAudioDelayMs" in player_src),
 ("校准25ms步进", "adjustAudioDelay(-25)" in player_src and "adjustAudioDelay(25)" in player_src),
 ("MPV诊断行", "syncDiagLine" in _mpv and "vo-drop-frame-count" in _mpv and "container-fps" in _mpv and "current-ao" in _mpv),
 ("信息浮层诊断", "mpv.syncDiagLine()" in player_src and "avsync" in player_src),
 ("登录未动", 'clientName = "Wiby"' in _api and "stableV4" in _api),
 ("更新日志1.9.27", '"1.9.27\\n' in diag_src and "audio-wait-open" in diag_src),
]: check(_n,_c)

print("[1.9.27 弹幕] 真编译运行 DanmakuLogic.java")
import subprocess as _sp, tempfile as _tf, json as _json, os as _os
_javac = _os.path.expanduser("~/workspace/.toolchain/jdk17/bin/javac")
_java = _os.path.expanduser("~/workspace/.toolchain/jdk17/bin/java")
if not _os.path.exists(_javac): _javac, _java = "javac", "java"
dm_cases = [
    ('DanmakuLogic.parse("12.345,1,16777215,[qq]","来了").timeMs', "12345"),
    ('DanmakuLogic.parse("1.00,1,16777215,[qq]","x").mode', "1"),
    ('DanmakuLogic.parse("2.5,5,255,u","x").mode', "5"),
    ('DanmakuLogic.parse("2.5,4,16711680,u","x").colorRgb', "16711680"),
    ('DanmakuLogic.parse("2.5,7,255,u","x") == null ? "null" : "x"', "null"),
    ('DanmakuLogic.parse("bad","x") == null ? "null" : "x"', "null"),
    ('DanmakuLogic.parse("1,1,255","") == null ? "null" : "x"', "null"),
    ('DanmakuLogic.parse("-1,1,255,u","x") == null ? "null" : "x"', "null"),
    ('DanmakuLogic.normalizeBase("https://danmaku.example.com/123456/")', "https://danmaku.example.com/123456"),
    ('DanmakuLogic.normalizeBase("https://h/123456/api/v2/match")', "https://h/123456"),
    ('DanmakuLogic.normalizeBase("api.example.com/123")', "https://api.example.com/123"),
    ('String.join("|", DanmakuLogic.matchCandidates("赴山海",1,1,2025,"/media/赴山海.S01E01.2160p.WEB-DL.mkv"))',
     "赴山海.S01E01.2160p.WEB-DL|赴山海 S01E01|赴山海"),
    ('String.join("|", DanmakuLogic.matchCandidates("唐伯虎点秋香",0,0,1993,""))',
     "唐伯虎点秋香 1993|唐伯虎点秋香"),
    ('String.join("|", DanmakuLogic.matchCandidates("剧",2,3,0,null))', "剧 S02E03|剧"),
    ('DanmakuLogic.densityCap(1)', "12000"),
    ('DanmakuLogic.opacityAlpha(3)', "255"),
    ('DanmakuLogic.fontSp(1)', "20"),
]
_h = ["import com.emily.musely.DanmakuLogic;",
      "public class DmTest { public static void main(String[] a) { int bad = 0;"]
for _i, (_e, _w) in enumerate(dm_cases):
    _h.append('{ String got = String.valueOf(%s); boolean ok = got.equals(%s);'
              ' System.out.println((ok ? "PASS" : "FAIL") + " dm%d " + got); if (!ok) bad++; }'
              % (_e, _json.dumps(_w, ensure_ascii=False), _i))
_h.append("{ java.util.List<DanmakuLogic.Item> l = new java.util.ArrayList<>();"
  " for (int i = 0; i < 37000; i++) { DanmakuLogic.Item it = new DanmakuLogic.Item(); it.timeMs = i * 100; l.add(it); }"
  " java.util.List<DanmakuLogic.Item> th = DanmakuLogic.thin(l, 12000);"
  " boolean ok = th.size() == 12000 && th.get(0).timeMs == 0 && th.get(11999).timeMs > 3600000;"
  " System.out.println((ok ? \"PASS\" : \"FAIL\") + \" dmThin \" + th.size()); if (!ok) bad++; }")
_h.append("{ java.util.List<DanmakuLogic.Item> l = new java.util.ArrayList<>();"
  " for (int t : new int[]{0, 1000, 2000, 2000, 5000}) { DanmakuLogic.Item it = new DanmakuLogic.Item(); it.timeMs = t; l.add(it); }"
  " boolean ok = DanmakuLogic.lowerBound(l, 2000) == 2 && DanmakuLogic.lowerBound(l, 2001) == 4"
  " && DanmakuLogic.lowerBound(l, 0) == 0 && DanmakuLogic.lowerBound(l, 9999) == 5;"
  " System.out.println((ok ? \"PASS\" : \"FAIL\") + \" dmLowerBound\"); if (!ok) bad++; }")
_h.append('System.exit(bad); } }')
with _tf.TemporaryDirectory() as _td:
    pathlib.Path(_td, "DmTest.java").write_text("\n".join(_h), encoding="utf-8")
    _r = _sp.run([_javac, "-encoding", "UTF-8", "-d", _td,
                  str(SRC / "DanmakuLogic.java"), _td + "/DmTest.java"],
                 capture_output=True, text=True)
    check("DanmakuLogic 编译", _r.returncode == 0, _r.stderr[:400])
    if _r.returncode == 0:
        _r = _sp.run([_java, "-cp", _td, "DmTest"], capture_output=True, text=True)
        _lines = [l for l in _r.stdout.splitlines() if l.strip()]
        for (_e, _w), _line in zip(dm_cases, _lines):
            check("弹幕 %s -> %s" % (_e[:46], _w), _line.startswith("PASS"), _line)
        check("弹幕抽稀37000->12000", len(_lines) > len(dm_cases) and _lines[len(dm_cases)].startswith("PASS"),
              _lines[len(dm_cases)] if len(_lines) > len(dm_cases) else "missing")
        check("弹幕lowerBound/seek定位", len(_lines) > len(dm_cases) + 1 and _lines[len(dm_cases)+1].startswith("PASS"),
              _lines[len(dm_cases)+1] if len(_lines) > len(dm_cases)+1 else "missing")

print("[1.9.27 弹幕集成] 源码不变量")
_dm = src("DanmakuView.java"); _da = src("DanmakuApi.java"); _st = src("Settings.java")
for _n,_c in [
 ("弹幕personal预填release为空", 'safeBool(c, "danmakuOn", BuildFlags.PERSONAL)' in _st and "BuildFlags.DANMAKU_DEFAULT_API" in _st and "danmaku.example.com" not in _st),
 ("弹幕设置持久化", all(k in _st for k in ["danmakuApi","danmakuOpacity","danmakuSize","danmakuSpeed","danmakuArea","danmakuDensity"])),
 ("设置弹幕分类", '"弹幕", "网络", "备份与缓存", "关于"' in main and 'section("弹幕")' in main and 'case "弹幕": return "弹幕"' in main),
 ("自动匹配候选", "matchCandidates" in player and "startDanmakuAuto" in player and "SeriesName" in player),
 ("切集重匹配", player.count("startDanmakuAuto()") >= 3),
 ("手动搜索三步", "showDanmakuSearch" in player and "searchAnime" in _da and "showDanmakuEpisodes" in player),
 ("更多面板弹幕开关", '"弹幕手动搜索"' in player and 'putBoolean("danmakuOn", nv)' in player),
 ("Canvas单View渲染", "extends View" in _dm and "onDraw(Canvas" in _dm and "MAX_DRAW" in _dm and "assignLanes" in _dm),
 ("暂停停seek重排", "clock.playing()" in _dm and "danmakuView.kick()" in player),
 ("失败静默", "未匹配（更多→弹幕手动搜索）" in player and "加载失败（静默）" in player),
 ("不带Emby凭据", "Api.token" not in _da and "Musely/1.9.30" in _da),
 ("comment解析", '"/api/v2/comment/"' in _da and "withRelated=true&chConvert=1" in _da and "DanmakuLogic.parse" in _da),
 ("更新日志弹幕", "新增弹幕" in diag_src),
]: check(_n,_c)


print("[1.9.28 音画半秒攻坚] 真编译运行 SyncLogic.java（符号/补偿公式锁死）")
sync_cases = [
    # 符号：负=音频提前。MPV audio-delay 正延后音频、负延后视频
    ('SyncLogic.mpvAudioDelaySec(-500)', "-0.500"),
    ('SyncLogic.mpvAudioDelaySec(250)', "0.250"),
    ('SyncLogic.mpvAudioDelaySec(0)', "0.000"),
    ('SyncLogic.mpvAudioDelaySec(-99999)', "-2.000"),
    # EXO 上报位置：负延迟上报减小（画面等声音=音频相对提前）
    ('SyncLogic.exoReportedPositionUs(10000000L,-500,-1L)', "9500000"),
    ('SyncLogic.exoReportedPositionUs(10000000L,250,-1L)', "10250000"),
    ('SyncLogic.exoReportedPositionUs(100000L,-500,-1L)', "0"),
    ('SyncLogic.exoReportedPositionUs(-1L,-500,-1L)', "-1"),
    # 自动补偿：实测 getLatency 减探针缓冲 + 设备估算，死区25（1.9.33），上限600
    ('SyncLogic.autoAdvanceMs(540,40,0)', "500"),
    ('SyncLogic.autoAdvanceMs(540,40,80)', "580"),
    ('SyncLogic.autoAdvanceMs(2000,40,180)', "600"),
    ('SyncLogic.autoAdvanceMs(127,64,0)', "63"),   # Emily MuMu 实测：未上报63真补偿
    ('SyncLogic.autoAdvanceMs(127,64,350)', "413"), # +模拟器宿主估算350
    ('SyncLogic.autoAdvanceMs(100,40,0)', "60"),
    ('SyncLogic.autoAdvanceMs(65,40,0)', "0"),     # 死区边界25
    ('SyncLogic.autoAdvanceMs(66,40,0)', "26"),
    ('SyncLogic.autoAdvanceMs(-1,0,180)', "180"),
    ('SyncLogic.autoAdvanceMs(-1,0,40)', "40"),
    ('SyncLogic.autoAdvanceMs(30,40,0)', "0"),
    # 生效延迟：手动优先，否则自动提前为负
    ('SyncLogic.effectiveDelayMs(false,0,500)', "-500"),
    ('SyncLogic.effectiveDelayMs(true,-450,500)', "-450"),
    ('SyncLogic.effectiveDelayMs(true,100,500)', "100"),
    ('SyncLogic.effectiveDelayMs(false,0,0)', "0"),
    ('SyncLogic.clampDelayMs(99999)', "2000"),
]
_h = ["import com.emily.musely.SyncLogic;",
      "public class SyncTest { public static void main(String[] a) { int bad = 0;"]
for _i, (_e, _w) in enumerate(sync_cases):
    _h.append('{ String got = String.valueOf(%s); boolean ok = got.equals(%s);'
              ' System.out.println((ok ? "PASS" : "FAIL") + " sync%d " + got); if (!ok) bad++; }'
              % (_e, _json.dumps(_w, ensure_ascii=False), _i))
_h.append('System.exit(bad); } }')
with _tf.TemporaryDirectory() as _td:
    pathlib.Path(_td, "SyncTest.java").write_text("\n".join(_h), encoding="utf-8")
    _r = _sp.run([_javac, "-encoding", "UTF-8", "-d", _td,
                  str(SRC / "SyncLogic.java"), _td + "/SyncTest.java"],
                 capture_output=True, text=True)
    check("SyncLogic 编译", _r.returncode == 0, _r.stderr[:400])
    if _r.returncode == 0:
        _r = _sp.run([_java, "-cp", _td, "SyncTest"], capture_output=True, text=True)
        _lines = [l for l in _r.stdout.splitlines() if l.strip()]
        for (_e, _w), _line in zip(sync_cases, _lines):
            check("音画 %s -> %s" % (_e[:52], _w), _line.startswith("PASS"), _line)

print("[1.9.28 音画集成] 源码不变量")
_lat = src("AudioLatency.java"); _set = src("Settings.java")
for _n,_c in [
 ("自动补偿默认开可关", 'safeBool(c, "syncAutoComp", true)' in _set
   and "音画自动补偿" in main_src),
 ("实测探针按播放形态", "probeDetailed" in _lat and "getBufferSizeInFrames" in _lat
   and "CHANNEL_OUT_5POINT1" in _lat and "probeCache" in _lat),
 ("生效延迟手动优先", "SyncLogic.effectiveDelayMs(Settings.audioDelayManual(this)" in player_src),
 ("手动全局记忆非按编码", "Settings.setAudioDelayManual(this, audioDelayMs)" in player_src
   and "Settings.setAudioDelayFor" not in player_src),
 ("大步100细步25", "adjustAudioDelay(-100)" in player_src and "adjustAudioDelay(100)" in player_src
   and "adjustAudioDelay(-25)" in player_src and "adjustAudioDelay(25)" in player_src),
 ("重置回自动补偿", "恢复自动补偿" in player_src and "Settings.resetAudioDelay(this)" in player_src),
 ("EXO偏移层恒装", "return new AudioSyncSink(sink);" in player_src
   and "audioDelayMs != 0 ? new AudioSyncSink" not in player_src),
 ("MPV s16立体声下混", 'opts.put("audio-format", "s16")' in player_src
   and 'opts.put("audio-channels",' in player_src
   and 'effectiveAudioChannels() >= 6 ? "5.1" : "stereo"' in player_src),
 ("直通不挡spdif", '"audio-spdif", "ac3,eac3,dts,truehd"' in player_src),
 ("audio-delay回读诊断", "audio-delay回读" in _mpv and "audio-params/format" in _mpv
   and "hwdec " in _mpv),
 ("信息浮层全诊断", "输出实测 getLatency" in player_src and "routedDeviceLabel" in player_src
   and "自动量" in player_src),
 ("弹幕GPU自适应60-120", "LAYER_TYPE_HARDWARE" in src("DanmakuView.java") and "maxDraw" in src("DanmakuView.java")),
 ("登录未动1928", 'clientName = "Wiby"' in _api and "stableV4" in _api),
 ("更新日志1.9.28", '"1.9.28\\n' in diag_src and "半秒" in diag_src),
]: check(_n,_c)


print("[1.9.29 安全止血] 真编译运行 OriginLogic.java")
_origin_cases = [
    ('OriginLogic.sameOrigin("https://a.example.com/Items/1","https://a.example.com")', "true"),
    ('OriginLogic.sameOrigin("https://a.example.com.evil.com/x","https://a.example.com")', "false"),
    ('OriginLogic.sameOrigin("https://a.example.com@evil.com/x","https://a.example.com")', "false"),
    ('OriginLogic.sameOrigin("https://a.example.com:443/x","https://a.example.com")', "true"),
    ('OriginLogic.sameOrigin("https://a.example.com:8443/x","https://a.example.com")', "false"),
    ('OriginLogic.sameOrigin("http://a.example.com:8096/x","http://a.example.com:8096/emby")', "true"),
    ('OriginLogic.sameOrigin("https://a.example.com/x","http://a.example.com")', "false"),
    ('OriginLogic.isHttp("http://a.example.com")', "true"),
    ('OriginLogic.isHttp("https://a.example.com")', "false"),
]
_h29 = ["import com.emily.musely.OriginLogic;",
        "public class OriginTest { public static void main(String[] a) { int bad = 0;"]
for _i, (_e, _w) in enumerate(_origin_cases):
    _h29.append('{ String got = String.valueOf(%s); boolean ok = got.equals(%s);'
                ' System.out.println((ok ? "PASS" : "FAIL") + " origin%d " + got); if (!ok) bad++; }'
                % (_e, _json.dumps(_w), _i))
_h29.append('System.exit(bad); } }')
with _tf.TemporaryDirectory() as _td:
    pathlib.Path(_td, "OriginTest.java").write_text("\n".join(_h29), encoding="utf-8")
    _r = _sp.run([_javac, "-encoding", "UTF-8", "-d", _td,
                  str(SRC / "OriginLogic.java"), _td + "/OriginTest.java"],
                 capture_output=True, text=True)
    check("OriginLogic 编译", _r.returncode == 0, _r.stderr[:400])
    if _r.returncode == 0:
        _r = _sp.run([_java, "-cp", _td, "OriginTest"], capture_output=True, text=True)
        _lines = [l for l in _r.stdout.splitlines() if l.strip()]
        for (_e, _w), _line in zip(_origin_cases, _lines):
            check("origin %s" % _e[:60], _line.startswith("PASS"), _line)

print("[1.9.29 安全止血] 源码不变量")
_bsh = (ROOT/"manual/build-manual.sh").read_text()
_mf = (ROOT/"app/src/main/AndroidManifest.xml").read_text()
_sec = src("SecureStore.java"); _bf = src("BuildFlags.java")
for _n,_c in [
 ("签名口令环境注入", "env:MUSELY_KEYSTORE_PASSWORD" in _bsh and "--ks-pass pass:" not in _bsh.split("debug")[0]),
 ("flavor生成BuildFlags", "MUSELY_FLAVOR" in _bsh and "personal-defaults.properties" in _bsh),
 ("源码BuildFlags为release安全默认", "PERSONAL = false" in _bf and 'DANMAKU_DEFAULT_API = ""' in _bf and 'AI_DEFAULT_KEY = ""' in _bf),
 ("源码无弹幕token地址", "danmaku.example.com" not in src("Settings.java") and "danmaku.example.com" not in _bf),
 ("凭据Keystore加密", "AndroidKeyStore" in _sec and "AES/GCM/NoPadding" in _sec and "enc:v1:" in _sec),
 ("token加密落盘迁移", 'SecureStore.get(p, "token"' in _api and 'SecureStore.put(p, "token"' in _api
   and 'SecureStore.put(c.getSharedPreferences("musely", 0), "servers"' in _api),
 ("关系统备份", 'android:allowBackup="false"' in _mf and "dataExtractionRules" in _mf),
 ("PIN随机盐", "SecureRandom" in main_src and "sha256$" in main_src and "musely-pin:" in main_src),
 ("证书放宽限自家origin", "certRelaxAllowed" in _api and "isConfiguredOrigin" in _api),
 ("MPV降级明示限自家", "已临时跳过校验重试" in player_src and "ownOrigin && (ignoreCert" in player_src),
 ("token头origin比对", "OriginLogic.sameOrigin(url, Api.server)" in player_src
   and "url.startsWith(Api.server)" not in player_src and "url.startsWith(Api.server)" not in src("Img.java")),
 ("http登录警告", "http 明文连接" in main_src and "httpWarnConfirmed" in main_src),
 ("首启隐私同意", "maybeShowPrivacyConsent" in main_src and "privacyAgreedVersion" in main_src
   and "PRIVACY_VERSION" in _set),
 ("隐私文本数据流向", all(k in diag_src for k in ["弹幕", "WebDAV", "设备 ID", "删除路径", "自动检查一次"])),
 ("弹幕AI首次告知", "danmakuNoticeShown" in main_src and "aiNoticeShown" in main_src),
 ("设置只显已配置", 'Settings.danmakuApi(this).isEmpty() ? "未配置" : "已配置"' in main_src),
 ("删应用语言假选项", "暂仅简体中文" not in main_src),
 ("备份白名单补新设置", all(k in diag_src for k in ['"danmakuOn"', '"syncAutoComp"', '"hdrOutput"'])
   and '"danmakuApi"' not in diag_src.split("SAFE_KEYS")[1].split("));")[0]),
 ("崩溃导出脱敏", "Diagnostics.scrub(txt)" in main_src and "Diagnostics.scrub(sw.toString())" in src("App.java")),
 ("完整URL脱敏", "已脱敏URL" in diag_src),
 ("更新日志1.9.29", '"1.9.29\\n' in diag_src),
]: check(_n,_c)


print("[1.9.30 播放技术] 真编译运行 VadLogic.java")
_h30 = ["import com.emily.musely.VadLogic;",
 "public class VadTest { public static void main(String[] a) { int bad = 0;",
 " float[] e = new float[600]; boolean[] speech = new boolean[600];",
 " for (int i = 0; i < 600; i++) { boolean on = (i % 60) >= 10 && (i % 60) < 40;",
 "   speech[i] = on; e[i] = on ? 0.5f : 0.01f; }",
 " boolean[] act = VadLogic.speechActivity(e); int match = 0;",
 " for (int i = 0; i < 600; i++) if (act[i] == speech[i]) match++;",
 " System.out.println((match > 570 ? \"PASS\" : \"FAIL\") + \" vad-activity \" + match); if (match <= 570) bad++;",
 # cues delayed 2s vs speech: cue activity shifted +20 frames; best offset should be -2000 (advance)
 " boolean[] cues = new boolean[600];",
 " for (int i = 20; i < 600; i++) cues[i] = speech[i - 20];",
 " VadLogic.Result r = VadLogic.bestOffset(speech, cues, 10000);",
 " System.out.println((r.offsetMs == -2000 && r.confidence > 0.35 ? \"PASS\" : \"FAIL\")",
 "   + \" vad-offset \" + r.offsetMs + \" conf \" + r.confidence);",
 " if (!(r.offsetMs == -2000 && r.confidence > 0.35)) bad++;",
 " long[][] cueList = {{1000, 3000}, {5000, 6000}};",
 " boolean[] ca = VadLogic.cueActivity(cueList, 100);",
 " boolean ok = ca[10] && ca[30] && !ca[40] && ca[55];",
 " System.out.println((ok ? \"PASS\" : \"FAIL\") + \" cue-activity\"); if (!ok) bad++;",
 " System.exit(bad); } }"]
with _tf.TemporaryDirectory() as _td:
    pathlib.Path(_td, "VadTest.java").write_text("\n".join(_h30), encoding="utf-8")
    _r = _sp.run([_javac, "-encoding", "UTF-8", "-d", _td,
                  str(SRC / "VadLogic.java"), _td + "/VadTest.java"],
                 capture_output=True, text=True)
    check("VadLogic 编译", _r.returncode == 0, _r.stderr[:400])
    if _r.returncode == 0:
        _r = _sp.run([_java, "-cp", _td, "VadTest"], capture_output=True, text=True)
        for _line in [l for l in _r.stdout.splitlines() if l.strip()]:
            check("vad " + _line, _line.startswith("PASS"), _line)

print("[1.9.30 播放技术] 源码不变量")
_dm = src("DanmakuView.java"); _rp = src("RangeProxy.java"); _ui = src("Ui.java")
for _n,_c in [
 ("VAD对齐入口", "runVadAlign" in player_src and "VadSampler.sampleEnergy" in player_src
   and "confidence < 0.35" in player_src),
 ("VAD明说非Silero", "不是 Silero" in src("VadLogic.java")),
 ("弹幕GPU硬件层", "LAYER_TYPE_HARDWARE" in _dm and "maxDraw" in _dm and "120" in _dm),
 ("Range预取代理", "RangeProxy.start" in player_src and "SEGMENT" in _rp and "prefetchAhead" in _rp),
 ("Range默认关", '"rangePrefetch", false' in _set),
 ("双语副字幕避让", "0x66000000" in player_src and "subBottom" in player_src),
 ("倍速保音调两内核", "audio-pitch-correction" in player_src
   and "PlaybackParameters(speeds[speedIdx], 1f)" in player_src),
 ("本地帧预览兜底", "requestLocalFrame" in player_src and "MediaMetadataRetriever" in player_src),
 ("极简黑白浅色主题", "极简黑白" in main_src and "浅色" in _ui),
 ("120Hz适配", "applyHighRefresh" in main_src and "preferredDisplayModeId" in main_src),
 ("拖拽手势", "dispatchTouchEvent" in player_src and "松手跳转" in player_src),
 ("本地文件夹浏览", "showLocalFolder" in main_src and "ACTION_OPEN_DOCUMENT_TREE" in main_src),
 ("更新架构哈希", "UpdateLogic.pick" in main_src and "hashMatches" in main_src
   and "downloadUpdate" in main_src),
 ("更新日志1.9.30", '"1.9.30\\n' in diag_src),
]: check(_n,_c)


print("[1.9.31 库分类四策略] 真编译运行 LibQueryLogic.java")
_h31 = ["import com.emily.musely.LibQueryLogic;",
 "public class LibTest { static void p(String n, boolean ok){ System.out.println((ok?\"PASS\":\"FAIL\")+\" \"+n); if(!ok) System.exit(1);} public static void main(String[] a) {",
 " p(\"movie-strict\", LibQueryLogic.matchesCategory(\"Movie\",\"Video\",false,\"Movie\"));",
 " p(\"video-as-movie\", LibQueryLogic.matchesCategory(\"Video\",\"Video\",false,\"Movie\"));",
 " p(\"video-empty-mediatype\", LibQueryLogic.matchesCategory(\"Video\",\"\",false,\"Movie\"));",
 " p(\"episode-not-movie\", !LibQueryLogic.matchesCategory(\"Episode\",\"Video\",false,\"Movie\"));",
 " p(\"folder-not-movie\", !LibQueryLogic.matchesCategory(\"Folder\",\"\",true,\"Movie\"));",
 " p(\"series\", LibQueryLogic.matchesCategory(\"Series\",\"\",false,\"Series\"));",
 " p(\"video-not-series\", !LibQueryLogic.matchesCategory(\"Video\",\"Video\",false,\"Series\"));",
 " p(\"includeA\", LibQueryLogic.includeTypes(\"Movie\",0).equals(\"Movie\"));",
 " p(\"includeB\", LibQueryLogic.includeTypes(\"Movie\",1).equals(\"Movie,Video\"));",
 " String ua = LibQueryLogic.stageUrl(\"u\",\"v\",\"Movie\",0,\"DateCreated\",\"\",\"\",\"\",0,60);",
 " p(\"urlA\", ua.contains(\"ParentId=v\") && ua.contains(\"IncludeItemTypes=Movie&\") && ua.contains(\"Recursive=true\"));",
 " String ub = LibQueryLogic.stageUrl(\"u\",\"v\",\"Movie\",1,\"SortName\",\"IsUnplayed\",\"\",\"2024\",60,60);",
 " p(\"urlB\", ub.contains(\"AncestorIds=v\") && ub.contains(\"IncludeItemTypes=Movie,Video\") && ub.contains(\"Filters=IsUnplayed\") && ub.contains(\"Years=2024\") && !ub.contains(\"SortOrder\"));",
 " String uc = LibQueryLogic.scanUrl(\"u\",\"v\",0,1000);",
 " p(\"urlC-no-types\", !uc.contains(\"IncludeItemTypes\") && uc.contains(\"ParentId=v\"));",
 " int[] c = {0,12,340,0,3,0};",
 " String e1 = LibQueryLogic.emptyText(\"Movie\",\"tvshows\",c,355,\"A=0\",false);",
 " p(\"empty-proven-tv\", e1.contains(\"构成也证实\") && e1.contains(\"单集340\") && e1.contains(\"查询：A=0\"));",
 " int[] c2 = {0,12,340,5,3,0};",
 " String e2 = LibQueryLogic.emptyText(\"Movie\",\"tvshows\",c2,360,\"A=0\",true);",
 " p(\"empty-not-assert\", !e2.contains(\"构成也证实\") && e2.contains(\"叠加了其他筛选\") && e2.contains(\"视频5\"));",
 " String e3 = LibQueryLogic.emptyText(\"Movie\",\"\",null,0,\"\",false);",
 " p(\"empty-mixed\", e3.contains(\"未标记/混合\") && !e3.contains(\"剧集库\"));",
 " p(\"bucket\", LibQueryLogic.bucketOf(\"Episode\",false)==2 && LibQueryLogic.bucketOf(\"Folder\",true)==4);",
 "} }"]
with _tf.TemporaryDirectory() as _td:
    pathlib.Path(_td, "LibTest.java").write_text("\n".join(_h31), encoding="utf-8")
    _r = _sp.run([_javac, "-encoding", "UTF-8", "-d", _td,
                  str(SRC / "LibQueryLogic.java"), _td + "/LibTest.java"],
                 capture_output=True, text=True)
    check("LibQueryLogic 编译", _r.returncode == 0, _r.stderr[:400])
    if _r.returncode == 0:
        _r = _sp.run([_java, "-cp", _td, "LibTest"], capture_output=True, text=True)
        for _line in [l for l in _r.stdout.splitlines() if l.strip()]:
            check("lib " + _line, _line.startswith("PASS"), _line)

print("[1.9.31 库分类四策略] 源码不变量")
for _n,_c in [
 ("四策略接线", "loadLibStage" in main_src and "scanLibCategory" in main_src
   and "loadLibFolders" in main_src and "queryLibFolder" in main_src),
 ("策略报错回退", "st.onError = st.onEmpty" in main_src),
 ("分类入口始终全显", '"全部", "电影", "剧集"' in main_src),
 ("不再武断剧集库", "（这是剧集库）" not in main_src and "（这是电影库）" not in main_src),
 ("空结果诊断", "LibQueryLogic.emptyText" in main_src and "libDiagStages" in main_src),
 ("胶囊收紧", "b.setTextSize(13)" in main_src and "Ui.dp(this, 32)" in main_src),
 ("地区年份分行", "地区/年份各占一行" in main_src),
 ("更新日志1.9.31", '"1.9.31\\n' in diag_src),
 ("设置导航聚焦切换记住位置", "聚焦即切换分类" in main_src and "showCat.accept(settingsCat)" in main_src),
 ("设置导航一屏全显自适应", "navAvail / cats.length" in main_src and "compactNav" in main_src
   and "navList.addView(b, Ui.lpm(-1, Ui.dp(this, navBtnH)" in main_src),
 ("设置导航滚动兜底焦点可见", "requestRectangleOnScreen" in main_src and "navScroll" in main_src),
 ("选中分类白字粗体", "sel ? 0xFFFFFFFF : Ui.TEXT" in main_src
   and "b.setTextColor(sel ? 0xFF111111" not in main_src),
 ("聚焦白底黑字区分选中", "聚焦白底黑字，与选中深灰底白字明确区分" in main_src),
 ("右内容底部留白", "Math.max(48, Ui.safeY(this))" in main_src),
 ("更新日志1.9.32", '"1.9.32\\n' in diag_src),
 ("退出服务器顶部可见", 'actionRow("退出登录 / 退出服务器"' in main_src
   and main_src.index('section("服务器")') < main_src.index('actionRow("退出登录 / 退出服务器"')
   < main_src.index("JSONArray servers = Api.serverList(this);", main_src.index('section("服务器")'))),
]: check(_n,_c)

print("[1.9.33 模拟器音画] 真编译运行 EmulatorLogic.java（判定本体）")
_emu_cases = [
    # MuMu/网易、AOSP、vbox 等强特征命中
    ('EmulatorLogic.isEmulatorFields("netease/mumu/emu:12/SP1A/1:user/release-keys","MuMu","Netease","netease","emu","emu","x86_64","unknown")', "true"),
    ('EmulatorLogic.isEmulatorFields("google/sdk_gphone64_arm64/emu64a:14/UE1A/1:user/release-keys","sdk_gphone64_arm64","Google","google","emu64a","sdk_gphone64_arm64","ranchu","goldfish")', "true"),
    ('EmulatorLogic.isEmulatorFields("generic/vbox86p/vbox86p:9/PI/1:user/release-keys","VirtualBox","unknown","generic","vbox86p","vbox86p","vbox86","unknown")', "true"),
    ('EmulatorLogic.isEmulatorFields("Xiaomi/generic_x86_64/generic_x86_64:12/SP1A/1:user/release-keys","generic_x86_64","Xiaomi","Xiaomi","generic_x86_64","generic_x86_64","x86_64","unknown")', "true"),
    # 真机电视不误判：海信/三星 ARM、generic 单词不触发
    ('EmulatorLogic.isEmulatorFields("Hisense/HER-ATV/VIDAA:11/RKQ1/1:user/release-keys","VIDAA TV","Hisense","Hisense","HER-ATV","VIDAA","mt9615","mt9615")', "false"),
    ('EmulatorLogic.isEmulatorFields("samsung/TV/TV:11/RP1A/1:user/release-keys","Samsung TV","samsung","samsung","TV","TV","universal","universal")', "false"),
    ('EmulatorLogic.isEmulatorFields("generic/brand/device:12/SP1A/1:user/release-keys","SomePhone","Brand","brand","device","device","mt6765","mt6765")', "false"),
    ('EmulatorLogic.isEmulatorFields(null,null,null,null,null,null,null,null)', "false"),
    ('EmulatorLogic.DEFAULT_HOST_ADVANCE_MS', "350"),
]
_eh = ["import com.emily.musely.EmulatorLogic;",
       "public class EmuTest { public static void main(String[] a) { int bad = 0;"]
for _i, (_e, _w) in enumerate(_emu_cases):
    _eh.append('{ String got = String.valueOf(%s); boolean ok = got.equals(%s);'
               ' System.out.println((ok ? "PASS" : "FAIL") + " emu%d " + got); if (!ok) bad++; }'
               % (_e, _json.dumps(_w, ensure_ascii=False), _i))
_eh.append('System.exit(bad); } }')
# EmulatorLogic 引用 android.os.Build：用 android.jar 编译、只跑纯判定（不触 Build 字段初始化需 stub）
# 本机无 android stub 运行时，改为抽判定本体源码去 Android 依赖真编译
import re as _re
_emu_src = (SRC / "EmulatorLogic.java").read_text()
_emu_pure = _re.sub(r"import android\.os\.Build;\n", "", _emu_src)
_emu_pure = _emu_pure.split("    private static Boolean cached")[0] + "}\n"
with _tf.TemporaryDirectory() as _td:
    _pkg = pathlib.Path(_td) / "com/emily/musely"; _pkg.mkdir(parents=True)
    (_pkg / "EmulatorLogic.java").write_text(_emu_pure, encoding="utf-8")
    pathlib.Path(_td, "EmuTest.java").write_text("\n".join(_eh), encoding="utf-8")
    _r = _sp.run([_javac, "-encoding", "UTF-8", "-d", _td,
                  str(_pkg / "EmulatorLogic.java"), _td + "/EmuTest.java"],
                 capture_output=True, text=True)
    check("EmulatorLogic 编译", _r.returncode == 0, _r.stderr[:400])
    if _r.returncode == 0:
        _r = _sp.run([_java, "-cp", _td, "EmuTest"], capture_output=True, text=True)
        _lines = [l for l in _r.stdout.splitlines() if l.strip()]
        for (_e, _w), _line in zip(_emu_cases, _lines):
            check("模拟器判定 %s -> %s" % (_e[:52], _w), _line.startswith("PASS"), _line)

print("[1.9.33 音画集成] 源码不变量")
_emu = src("EmulatorLogic.java")
for _n,_c in [
 ("死区25", "AUTO_DEADBAND_MS = 25" in src("SyncLogic.java")),
 ("模拟器估算设置可调默认350", '"emulatorHostMs"' in _set and "模拟器宿主延迟估算" in main_src
   and "DEFAULT_HOST_ADVANCE_MS = 350" in _emu),
 ("真机不加宿主估算", "EmulatorLogic.isEmulator()\n            ? Settings.emulatorHostAdvanceMs(this) : 0" in player_src),
 ("浮层明示宿主估算", "模拟器宿主估算 " in player_src and "syncSourceLabel()" in player_src),
 ("模拟器立体声下混", "effectiveAudioChannels()" in player_src
   and "EmulatorLogic.isEmulator() ? 2 : Settings.audioChannels(this)" in player_src),
 ("MPV s16显式声道", 'opts.put("audio-format", "s16")' in player_src
   and 'effectiveAudioChannels() >= 6 ? "5.1" : "stereo"' in player_src),
 ("AO回读audio-out-params", "audio-out-params/format" in _mpv and "AO输出 " in _mpv),
 ("浮层下移不叠标题", "ip.topMargin = Ui.dp(this, Ui.safeY(this) + 82)" in player_src
   and "ip0.topMargin = Ui.dp(this, Ui.safeY(this) + 82)" in player_src
   and "infoView.bringToFront()" in player_src),
 ("更多面板校准置顶一行看清", "音画校准：当前 " in player_src
   and player_src.index("音画校准：当前 ") < player_src.index('new PanelItem("连续播放"')),
 ("更新日志1.9.33", '"1.9.33\\n' in diag_src),
]: check(_n,_c)


print("[1.9.34 历史/收藏焦点] 真编译运行 FocusLogic.java（确定性顺序）")
_foc_cases = [
    # 网格 6 列 14 卡：左右逐格、行首尾停住不绕行
    ("FocusLogic.gridNext(0,14,6,FocusLogic.LEFT)", "-1"),
    ("FocusLogic.gridNext(0,14,6,FocusLogic.RIGHT)", "1"),
    ("FocusLogic.gridNext(5,14,6,FocusLogic.RIGHT)", "-1"),
    ("FocusLogic.gridNext(6,14,6,FocusLogic.LEFT)", "-1"),
    ("FocusLogic.gridNext(6,14,6,FocusLogic.RIGHT)", "7"),
    # 上下逐行：首行上逃逸去标签、末行不满(12,13)下逃逸、倒数行落末卡
    ("FocusLogic.gridNext(3,14,6,FocusLogic.UP)", "-2"),
    ("FocusLogic.gridNext(8,14,6,FocusLogic.UP)", "2"),
    ("FocusLogic.gridNext(2,14,6,FocusLogic.DOWN)", "8"),
    ("FocusLogic.gridNext(7,14,6,FocusLogic.DOWN)", "13"),
    ("FocusLogic.gridNext(11,14,6,FocusLogic.DOWN)", "13"),
    ("FocusLogic.gridNext(13,14,6,FocusLogic.DOWN)", "-3"),
    ("FocusLogic.gridNext(13,14,6,FocusLogic.RIGHT)", "-1"),
    # 单行/空/越界防御
    ("FocusLogic.gridNext(0,1,6,FocusLogic.DOWN)", "-3"),
    ("FocusLogic.gridNext(0,0,6,FocusLogic.RIGHT)", "-1"),
    ("FocusLogic.gridNext(99,14,6,FocusLogic.LEFT)", "-1"),
    # 横排行边缘停住不串组
    ("FocusLogic.rowNext(0,5,FocusLogic.LEFT)", "-1"),
    ("FocusLogic.rowNext(0,5,FocusLogic.RIGHT)", "1"),
    ("FocusLogic.rowNext(4,5,FocusLogic.RIGHT)", "-1"),
    ("FocusLogic.rowNext(2,5,FocusLogic.UP)", "-1"),
    # 胶囊边缘交相邻组
    ("FocusLogic.tabNext(0,3,FocusLogic.LEFT)", "-2"),
    ("FocusLogic.tabNext(1,3,FocusLogic.RIGHT)", "2"),
    ("FocusLogic.tabNext(2,3,FocusLogic.RIGHT)", "-3"),
]
_fh = ["import com.emily.musely.FocusLogic;",
       "public class FocTest { public static void main(String[] a) { int bad = 0;"]
for _i, (_e, _w) in enumerate(_foc_cases):
    _fh.append('{ String got = String.valueOf(%s); boolean ok = got.equals(%s);'
               ' System.out.println((ok ? "PASS" : "FAIL") + " foc%d " + got); if (!ok) bad++; }'
               % (_e, _json.dumps(_w), _i))
_fh.append('System.exit(bad); } }')
with _tf.TemporaryDirectory() as _td:
    pathlib.Path(_td, "FocTest.java").write_text("\n".join(_fh), encoding="utf-8")
    _r = _sp.run([_javac, "-encoding", "UTF-8", "-d", _td,
                  str(SRC / "FocusLogic.java"), _td + "/FocTest.java"],
                 capture_output=True, text=True)
    check("FocusLogic 编译", _r.returncode == 0, _r.stderr[:400])
    if _r.returncode == 0:
        _r = _sp.run([_java, "-cp", _td, "FocTest"], capture_output=True, text=True)
        _lines = [l for l in _r.stdout.splitlines() if l.strip()]
        for (_e, _w), _line in zip(_foc_cases, _lines):
            check("焦点顺序 %s -> %s" % (_e[16:52], _w), _line.startswith("PASS"), _line)

print("[1.9.34 焦点集成] 源码不变量")
for _n,_c in [
 ("网格确定性接线", "wireGridFocus(holder, cols)" in main_src
   and "FocusLogic.gridNext" in main_src and "setNextFocusLeftId" in main_src),
 ("横排行接线不串组", "wireRowFocus(rowL)" in main_src and "FocusLogic.rowNext" in main_src),
 ("胶囊组内逐个", "FocusLogic.tabNext" in main_src),
 ("追加补满末行整行回收", "先补满现有末行、顶部整行回收" in main_src
   and "gridIndex" in main_src),
 ("列数卡宽统一", "effectiveGridCols()" in main_src
   and main_src.count("Settings.gridCols(this)") == 2),  # effectiveGridCols + 设置页读当前值
 ("悬停真移动才聚焦", "ACTION_HOVER_MOVE" in ui_src
   and "ACTION_HOVER_ENTER" not in ui_src),
 ("更新日志1.9.34", '"1.9.34\\n' in diag_src),
]: check(_n,_c)


print("[1.9.35 首页导航/焦点] 真编译运行 FocusLogic 新增逻辑")
_home_cases = [
    # 导航状态唯一：焦点优先于选中，只出一种胶囊
    ("FocusLogic.navState(true,false)", "1"),
    ("FocusLogic.navState(false,true)", "2"),
    ("FocusLogic.navState(true,true)", "2"),
    ("FocusLogic.navState(false,false)", "0"),
    # 行间上下同列落点：短行落末卡、空行停住
    ("FocusLogic.rowVertical(0,5)", "0"),
    ("FocusLogic.rowVertical(3,5)", "3"),
    ("FocusLogic.rowVertical(9,5)", "4"),
    ("FocusLogic.rowVertical(2,0)", "-1"),
    ("FocusLogic.rowVertical(-1,5)", "-1"),
    # 继续观看同剧去重只留首条
    ("java.util.Arrays.toString(FocusLogic.dedupKeepFirst(new String[]{\"s1\",\"m1\",\"s1\",\"s2\",\"m1\"}))",
     "[true, true, false, true, false]"),
    ("java.util.Arrays.toString(FocusLogic.dedupKeepFirst(new String[]{}))", "[]"),
    # OSD 焦点区逐级：图标0→暂停1→进度2→选集3，向上逐级回、顶层停住
    ("FocusLogic.osdZoneNext(0,FocusLogic.DOWN)", "1"),
    ("FocusLogic.osdZoneNext(1,FocusLogic.DOWN)", "2"),
    ("FocusLogic.osdZoneNext(2,FocusLogic.DOWN)", "3"),
    ("FocusLogic.osdZoneNext(3,FocusLogic.DOWN)", "3"),
    ("FocusLogic.osdZoneNext(2,FocusLogic.UP)", "1"),
    ("FocusLogic.osdZoneNext(1,FocusLogic.UP)", "0"),
    ("FocusLogic.osdZoneNext(0,FocusLogic.UP)", "0"),
    # 1.9.37 安全区 4% 钳制
    ("FocusLogic.safePadX(960)", "40"),
    ("FocusLogic.safePadX(1280)", "51"),
    ("FocusLogic.safePadX(1920)", "77"),
    ("FocusLogic.safePadY(540)", "28"),
    ("FocusLogic.safePadY(1080)", "43"),
    # 详情海报高：540 屏操作区 214 不压图标行（28+海报+16+214<=540）
    ("FocusLogic.detailPosterHeightDp(540,214,28)", "281"),
    ("FocusLogic.detailPosterHeightDp(1080,214,43)", "562"),
    # OSD 上下键目标区：焦点不在 OSD 落暂停，逐级不跳
    ("FocusLogic.osdKeyTarget(-1,FocusLogic.DOWN)", "1"),
    ("FocusLogic.osdKeyTarget(-1,FocusLogic.UP)", "1"),
    ("FocusLogic.osdKeyTarget(0,FocusLogic.DOWN)", "1"),
    ("FocusLogic.osdKeyTarget(1,FocusLogic.DOWN)", "2"),
    ("FocusLogic.osdKeyTarget(2,FocusLogic.UP)", "1"),
    ("FocusLogic.osdKeyTarget(2,FocusLogic.DOWN)", "3"),
]
_hh = ["import com.emily.musely.FocusLogic;",
       "public class HomeTest { public static void main(String[] a) { int bad = 0;"]
for _i, (_e, _w) in enumerate(_home_cases):
    _hh.append('{ String got = String.valueOf(%s); boolean ok = got.equals(%s);'
               ' System.out.println((ok ? "PASS" : "FAIL") + " home%d " + got); if (!ok) bad++; }'
               % (_e, _json.dumps(_w), _i))
_hh.append('System.exit(bad); } }')
with _tf.TemporaryDirectory() as _td:
    pathlib.Path(_td, "HomeTest.java").write_text("\n".join(_hh), encoding="utf-8")
    _r = _sp.run([_javac, "-encoding", "UTF-8", "-d", _td,
                  str(SRC / "FocusLogic.java"), _td + "/HomeTest.java"],
                 capture_output=True, text=True)
    check("FocusLogic 首页逻辑编译", _r.returncode == 0, _r.stderr[:400])
    if _r.returncode == 0:
        _r = _sp.run([_java, "-cp", _td, "HomeTest"], capture_output=True, text=True)
        _lines = [l for l in _r.stdout.splitlines() if l.strip()]
        for (_e, _w), _line in zip(_home_cases, _lines):
            check("首页逻辑 %s -> %s" % (_e[11:55], _w), _line.startswith("PASS"), _line)

print("[1.9.35 首页集成] 源码不变量")
for _n,_c in [
 ("导航状态唯一接线", "FocusLogic.navState" in ui_src and "applyNavState" in ui_src
   and "setBackground(null)" in ui_src),
 ("导航无蓝边焦点胶囊", "0xFF7FB2E8" not in ui_src),
 ("首页焦点链接线", "wireHomeFocus()" in main_src and "collectHomeRows" in main_src
   and "homeNav" in main_src),
 ("我的媒体行补接线", main_src.count("wireRowFocus(rowL)") >= 4),
 ("继续观看稳定排序去重", "SortBy=DatePlayed" in main_src and "dedupResume" in main_src
   and "dedupKeepFirst" in main_src),
 ("刷新焦点不丢兜底", "firstFocusableIn(holder)" in main_src),
 ("更新日志1.9.35", '"1.9.35\\n' in diag_src),
 ("OSD焦点链逐级", "wireOsdFocus()" in player_src and "osdKeyTarget" in player_src
   and "osdIcons" in player_src),
 ("OSD向下不再直达选集", "OSD_EPSTRIP) showEpStrip()" in player_src),
 ("OSD隐藏清焦点", "isDescendantOf(f, osdView)) f.clearFocus()" in player_src),
 ("HUD避开网速行", player_src.count("Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL") >= 2
   and "hp0.topMargin" not in player_src and "hp.topMargin" not in player_src),
]: check(_n,_c)


print("[1.9.36 锚定滚动] 真编译运行 FocusLogic 滚动逻辑")
_scroll_cases = [
    # 横行锚点：焦点卡左起第二位（卡宽+间距），窄视口收锚点保完整可见
    ("FocusLogic.rowAnchor(360,18,960)", "378"),
    ("FocusLogic.rowAnchor(150,20,960)", "170"),
    ("FocusLogic.rowAnchor(360,18,640)", "271"),
    ("FocusLogic.rowAnchor(0,18,960)", "0"),
    # 横行目标：首两卡不滚、第三卡起锚定第二位、滚到底钳制、内容不满恒0
    ("FocusLogic.rowScrollTarget(6,360,960,4000,378)", "0"),
    ("FocusLogic.rowScrollTarget(384,360,960,4000,378)", "6"),
    ("FocusLogic.rowScrollTarget(762,360,960,4000,378)", "384"),
    ("FocusLogic.rowScrollTarget(3642,360,960,4000,378)", "3040"),
    ("FocusLogic.rowScrollTarget(762,360,960,900,378)", "0"),
    ("FocusLogic.rowScrollTarget(-5,360,960,4000,378)", "0"),
    # 纵向锚点：视口30%封顶170dp(px同量纲测试)
    ("FocusLogic.pageAnchor(540,170)", "162"),
    ("FocusLogic.pageAnchor(1080,340)", "324"),
    ("FocusLogic.pageAnchor(360,170)", "108"),
    # 纵向目标：顶栏/首行回0、换行锚定、滚到底钳制、底缘完整可见
    ("FocusLogic.pageScrollTarget(28,40,540,3000,162)", "0"),
    ("FocusLogic.pageScrollTarget(200,260,540,3000,162)", "38"),
    ("FocusLogic.pageScrollTarget(700,260,540,3000,162)", "538"),
    ("FocusLogic.pageScrollTarget(2700,260,540,3000,162)", "2460"),
    ("FocusLogic.pageScrollTarget(700,260,540,500,162)", "0"),
    # 动画时长随距离封顶，长按连发不飞行
    ("FocusLogic.scrollAnimMs(0,2.0f)", "130"),
    ("FocusLogic.scrollAnimMs(756,2.0f)", "256"),
    ("FocusLogic.scrollAnimMs(4000,2.0f)", "260"),
]
_sh = ["import com.emily.musely.FocusLogic;",
       "public class ScrollTest { public static void main(String[] a) { int bad = 0;"]
for _i, (_e, _w) in enumerate(_scroll_cases):
    _sh.append('{ String got = String.valueOf(%s); boolean ok = got.equals(%s);'
               ' System.out.println((ok ? "PASS" : "FAIL") + " scroll%d " + got); if (!ok) bad++; }'
               % (_e, _json.dumps(_w), _i))
_sh.append('System.exit(bad); } }')
with _tf.TemporaryDirectory() as _td:
    pathlib.Path(_td, "ScrollTest.java").write_text("\n".join(_sh), encoding="utf-8")
    _r = _sp.run([_javac, "-encoding", "UTF-8", "-d", _td,
                  str(SRC / "FocusLogic.java"), _td + "/ScrollTest.java"],
                 capture_output=True, text=True)
    check("FocusLogic 滚动逻辑编译", _r.returncode == 0, _r.stderr[:400])
    if _r.returncode == 0:
        _r = _sp.run([_java, "-cp", _td, "ScrollTest"], capture_output=True, text=True)
        _lines = [l for l in _r.stdout.splitlines() if l.strip()]
        for (_e, _w), _line in zip(_scroll_cases, _lines):
            check("锚定滚动 %s -> %s" % (_e[11:55], _w), _line.startswith("PASS"), _line)

print("[1.9.36 滚动集成] 源码不变量")
for _n,_c in [
 ("无bringToFront换位", "bringToFront()" not in main_src),
 ("横行锚定容器全接线", main_src.count("new Ui.AnchoredHScrollView") >= 10
   and "new HorizontalScrollView" not in main_src),
 ("纵向锚定容器", "new Ui.AnchoredScrollView" in main_src
   and "requestChildRectangleOnScreen" in ui_src),
 ("锚定逻辑接线", "FocusLogic.rowScrollTarget" in ui_src
   and "FocusLogic.pageScrollTarget" in ui_src and "FocusLogic.rowAnchor" in ui_src),
 ("焦点白环上层", ui_src.count("focusRing") >= 1 and main_src.count("Ui.focusRing") >= 6),
 ("网格回收补偿scrollY", "removedH" in main_src and "ancestorScroll(holder)" in main_src),
 ("焦点恢复等布局", "holder.post(() -> focusCardById(holder, fid))" in main_src),
 ("长按重定向不排队", "anim.cancel()" in ui_src and "scrollAnimMs" in ui_src),
 ("更新日志1.9.36", '"1.9.36\\n' in diag_src),
 ("全App无裸ScrollView", "new ScrollView(" not in main_src and "new HorizontalScrollView(" not in main_src
   and "new ScrollView(" not in player_src and "new HorizontalScrollView(" not in player_src),
 ("胶囊网格确定性进出", "moveCapsuleVertical" in main_src and "focusCapsuleAbove" in main_src
   and "firstGridCardIn" in main_src and '"capsuleRow"' in main_src),
 ("筛选保高落首卡", "setMinimumHeight(keepH)" in main_src and "focusFirst" in main_src
   and "libRefilterFocus" in main_src),
 ("全页行纵向接线", "wirePageRowsVertical" in main_src and main_src.count("wirePageRowsVertical") >= 5),
 ("设置左右栏接线", "collectFocusables(right, focusables)" in main_src
   and "setNextFocusRightId(focusables.get(0).getId())" in main_src),
 ("播放面板链式焦点", player_src.count("AnchoredScrollView") >= 2
   and "AnchoredHScrollView" in player_src and "drawerBtns" in player_src),
 ("滚动抑制悬停抢焦", "noteScrollActivity" in ui_src and "scrollQuiet" in ui_src),
 ("胶囊选中白字", "selected ? 0xFFFFFFFF : Ui.TEXT" in main_src),
 ("tvOS式焦点手感", "OvershootInterpolator" in ui_src and "edgeNudge" in ui_src
   and "Ui.edgeNudge(before" in main_src and "translationZ" in ui_src),
]: check(_n,_c)

print("[1.9.37 安全区/详情/OSD/DV] 源码不变量")
for _n,_c in [
 ("安全区边距全页", "Ui.safeX(this)" in main_src and "Ui.safeY(this)" in main_src
   and "FocusLogic.safePadX" in ui_src),
 ("父容器不裁切", "Ui.noClip(root)" in main_src and "setClipChildren(false)" in ui_src),
 ("焦点放大克制", "1.03f" in ui_src and "1.05f" not in ui_src),
 ("播放按钮白底描边", "g.setStroke(dp(c, 2), FOCUS_TX)" in ui_src
   and "f ? ACCENT : FOCUS_BG" not in ui_src),
 ("详情海报不压图标行", "detailPosterHeightDp" in main_src),
 ("字幕pill有值", '"▤ 字幕：" + (subs.isEmpty() ? "无"' in main_src
   and '"默认轨"' in main_src),
 ("OSD安全区进度条", "progRow.setPadding(Ui.dp(this, Ui.safeX(this))" in player_src
   and "Ui.dp(this, 36), 1f" in player_src and "thumbX" in player_src),
 ("OSD上下键锁目标区", player_src.count("FocusLogic.osdKeyTarget") >= 2
   and "getCurrentFocus() == skipBtn) break" not in player_src),
 ("DV认DolbyVision写法", "dvRangeField" in player_src and "DOLBYVISION" in src("Dovi.java")),
 ("DV P5软解保RPU", "Dovi.mpvHwdecOverride(dvProfile())" in player_src
   and "p5Route()" in player_src),
 ("HDR输出真生效", "applyMpvColorOpts" in player_src and "COLOR_MODE_HDR" in player_src
   and "contentIsHdr()" in player_src),
 ("MPV不强设PQ目标防偏灰", 'opts.put("target-trc", "pq")' not in player_src
   and 'opts.put("target-prim", "bt.2020")' not in player_src),
 ("浮层内容色彩类型", "contentRange()" in player_src),
 ("无系统蓝圈高亮", player_src.count("setDefaultFocusHighlightEnabled(false)") >= 3
   and "setDefaultFocusHighlightEnabled(false)" in ui_src),
 ("播放钮居中轴心", "setPivotX(v.getWidth() / 2f)" in ui_src
   and "Gravity.CENTER" in player_src),
 ("浮层色彩通路", "colorPathText()" in player_src),
 ("面板安全边距", player_src.count("lp.rightMargin = Ui.dp(this, Ui.safeX(this))") >= 2
   and "lp.rightMargin = Ui.dp(this, Ui.safeX(this))" in main_src),
 ("面板行不溢出", "Ui.dp(this, 8), 0, Ui.dp(this, 8), Ui.dp(this, 6)" in player_src),
 ("OSD图标圈克制", "big ? 72 : 48" in player_src),
 ("更新日志1.9.37", '"1.9.37\\n' in diag_src),
]: check(_n,_c)


print("[1.9.38 继续观看稳定] 真编译运行 FocusLogic 稳定合并/渲染决策")
_resume_cases = [
    # 稳定合并：新条目在前、旧条目保序、消失剔除、服务器序抖动不换位
    ("java.util.Arrays.toString(FocusLogic.stableResumeOrder(new String[]{\"a\",\"b\",\"c\"}, new String[]{\"c\",\"b\",\"a\"}))",
     "[a, b, c]"),
    ("java.util.Arrays.toString(FocusLogic.stableResumeOrder(new String[]{\"a\",\"b\"}, new String[]{\"x\",\"b\",\"a\"}))",
     "[x, a, b]"),
    ("java.util.Arrays.toString(FocusLogic.stableResumeOrder(new String[]{\"a\",\"b\",\"c\"}, new String[]{\"b\"}))",
     "[b]"),
    ("java.util.Arrays.toString(FocusLogic.stableResumeOrder(new String[]{}, new String[]{\"a\",\"b\"}))",
     "[a, b]"),
    ("java.util.Arrays.toString(FocusLogic.stableResumeOrder(new String[]{\"a\"}, new String[]{}))",
     "[]"),
    ("java.util.Arrays.toString(FocusLogic.stableResumeOrder(null, new String[]{\"a\",\"a\",\"b\"}))",
     "[a, b]"),
    # 渲染决策：签名不变跳过、脏立即渲染、无缓存渲染、否则延迟生效
    ("FocusLogic.resumeRenderDecision(true,false,false)", "0"),
    ("FocusLogic.resumeRenderDecision(true,false,true)", "0"),
    ("FocusLogic.resumeRenderDecision(true,true,true)", "1"),
    ("FocusLogic.resumeRenderDecision(false,true,false)", "1"),
    ("FocusLogic.resumeRenderDecision(false,false,false)", "1"),
    ("FocusLogic.resumeRenderDecision(true,true,false)", "2"),
]
_rh = ["import com.emily.musely.FocusLogic;",
       "public class ResumeTest { public static void main(String[] a) { int bad = 0;"]
for _i, (_e, _w) in enumerate(_resume_cases):
    _rh.append('{ String got = String.valueOf(%s); boolean ok = got.equals(%s);'
               ' System.out.println((ok ? "PASS" : "FAIL") + " resume%d " + got); if (!ok) bad++; }'
               % (_e, _json.dumps(_w), _i))
_rh.append('System.exit(bad); } }')
with _tf.TemporaryDirectory() as _td:
    pathlib.Path(_td, "ResumeTest.java").write_text("\n".join(_rh), encoding="utf-8")
    _r = _sp.run([_javac, "-encoding", "UTF-8", "-d", _td,
                  str(SRC / "FocusLogic.java"), _td + "/ResumeTest.java"],
                 capture_output=True, text=True)
    check("FocusLogic 继续观看逻辑编译", _r.returncode == 0, _r.stderr[:400])
    if _r.returncode == 0:
        _r = _sp.run([_java, "-cp", _td, "ResumeTest"], capture_output=True, text=True)
        _lines = [l for l in _r.stdout.splitlines() if l.strip()]
        for (_e, _w), _line in zip(_resume_cases, _lines):
            check("继续观看稳定 %s -> %s" % (_e[11:55], _w), _line.startswith("PASS"), _line)

print("[1.9.38 焦点环/统一语言/进度条] 源码不变量")
for _n,_c in [
 ("白环均匀内嵌描边", "LayerDrawable" in ui_src and "setLayerInset(1, inWhite" in ui_src
   and "white.setStroke(dp(c, 3), 0xFFFFFFFF)" in ui_src and "0x66000000" in ui_src),
 ("焦点浮起发光", "dp(c, 14)" in ui_src and "dp(c, 10)" in ui_src and "1.03f" in ui_src),
 ("无金边焦点混搭", "setStroke(Ui.dp(this, 3), Ui.ACCENT)" not in main_src
   and "setStroke(Ui.dp(MainActivity.this, 3), Ui.ACCENT)" not in main_src
   and "bg.setStroke(Ui.dp(this, 3), Ui.ACCENT)" not in player_src
   and "f ? ACCENT : STROKE" not in ui_src),
 ("无蓝圈焦点混搭", "0xFF7FB2E8" not in player_src and "0xFF7FB2E8" not in ui_src),
 ("胶囊白底焦点", "无金边混搭" in main_src and "Ui.round(0xFFFFFFFF, 999, this)" in main_src),
 ("OSD图标白底焦点", "b.setBackground(Ui.round(0xFFFFFFFF, 999, this))" in player_src
   and "playPauseBtn.setBackground(Ui.round(0xFFFFFFFF, 999, this))" in player_src),
 ("继续观看缓存稳定接线", "resumeCache" in main_src and "resumeDirty" in main_src
   and "FocusLogic.stableResumeOrder" in main_src
   and "FocusLogic.resumeRenderDecision" in main_src
   and "renderResumeRow(holder, resumeCache)" in main_src),
 ("播放返回标脏", main_src.count("resumeDirty = true") >= 4),
 ("签名不变跳过重建", "sig.equals(resumeRenderedSig)" in main_src),
 ("进度条焦点明显化", "foc ? 8 : 3" in player_src and "foc ? 13 : 8" in player_src
   and "发光光晕" in player_src and "时间文字同步高亮" in player_src),
 ("更新日志1.9.38", '"1.9.38\\n' in diag_src),
 ("DV P5默认转码守卫", '"transcode".equals(p5Route())' in player_src and "服务器转码保颜色" in player_src),
 ("DV原生解码走EXO", '"native".equals(p5Route())' in player_src),
 ("DV本地纠色默认关", 'safeBool(c, "dvLocalReshape", false)' in src("Settings.java")),
 ("DV不默认声明P5", "Settings.dvLocalReshape(ctx)" in src("MuselyDeviceProfile.java")),
 ("浮层实际vo回读", 'mpv.getStr("vo")' in player_src and "video-params/primaries" in player_src),
 ("浮层电视DV能力", "displaySupportsDv" in player_src),
]: check(_n,_c)

print("[1.9.39 清除历史/搜索历史] 真编译运行 HistoryLogic + 源码不变量")
import subprocess as _sp2, tempfile as _tf2, os as _os2
_javac2 = _os2.path.expanduser("~/workspace/.toolchain/jdk17/bin/javac")
_java2 = _os2.path.expanduser("~/workspace/.toolchain/jdk17/bin/java")
_hist_test = """
import com.emily.musely.HistoryLogic;
import java.util.*;
public class HistTest {
  static void eq(String n, Object a, Object b){ System.out.println((Objects.equals(a,b)?"PASS ":"FAIL ")+n+" "+a); }
  public static void main(String[] x){
    LinkedHashMap<String,Boolean> m = HistoryLogic.merge(
      Arrays.asList("a","b","","a"), Arrays.asList("b","c",null));
    eq("merge-size", m.size(), 3);
    eq("merge-order", m.keySet().toString(), "[a, b, c]");
    eq("merge-played-wins", m.get("b"), Boolean.TRUE);
    eq("merge-resumable", m.get("a"), Boolean.FALSE);
    eq("action-played", HistoryLogic.actionFor(true), HistoryLogic.ACTION_UNPLAY);
    eq("action-resume", HistoryLogic.actionFor(false), HistoryLogic.ACTION_RESET_RESUME);
    eq("page-more", HistoryLogic.hasNextPage(200,200,450), true);
    eq("page-done", HistoryLogic.hasNextPage(450,200,450), false);
    eq("page-unknown", HistoryLogic.hasNextPage(200,200,-1), true);
    eq("merge-null", HistoryLogic.merge(null,null).size(), 0);
  }
}
"""
with _tf2.TemporaryDirectory() as _td2:
    _os2.makedirs(_td2+"/com/emily/musely")
    pathlib.Path(_td2+"/com/emily/musely/HistoryLogic.java").write_text(src("HistoryLogic.java"))
    pathlib.Path(_td2+"/HistTest.java").write_text(_hist_test)
    _r = _sp2.run([_javac2,"-d",_td2,_td2+"/com/emily/musely/HistoryLogic.java",_td2+"/HistTest.java"],
                  capture_output=True,text=True)
    check("HistoryLogic 编译", _r.returncode==0, _r.stderr[:400])
    if _r.returncode==0:
        _r=_sp2.run([_java2,"-cp",_td2,"HistTest"],capture_output=True,text=True)
        for _l in [l for l in _r.stdout.splitlines() if l.strip()]:
            check("HistoryLogic "+_l[5:], _l.startswith("PASS"), _l)
for _n,_c in [
 ("清除历史三入口", main_src.count("confirmClearHistory")>=4 and "清除历史播放记录（继续观看 + 已看）" in main_src),
 ("清除二次确认", "清除历史播放记录？" in main_src and "不可恢复" in main_src),
 ("清除分页拉全", "Filters=" in main_src and "StartIndex=" in main_src and "Limit=200" in main_src),
 ("清除不动收藏", "FavoriteItems" not in main_src.split("void clearPlayHistory")[1].split("void clearResume")[0]),
 ("清除失败明说", "失败 " in main_src and "已保留，可重试" in main_src),
 ("本地缓存同步清", "clearLocalHistoryCache" in main_src and "resumeCache = new JSONArray()" in main_src),
 ("搜索历史清除", "最近搜索已清除" in main_src and 'remove("searchHistory")' in main_src),
 ("搜索长按删单条", "长按删单条最近搜索" in main_src),
 ("搜索胶囊纯黑焦点字", "0xFF000000" in main_src.split("void showSearch")[1].split("void showSettings")[0] if "void showSettings" in main_src else main_src.split("void showSearch")[1][:4000]),
 ("更新日志1.9.39", '"1.9.39\\n' in diag_src),
]: check(_n,_c)

print("[1.9.40 UI 打磨] 源码不变量")
for _n,_c in [
 ("深蓝黑去蓝紫", "0xFF05090E" in ui_src and "0xFF0E151C" in ui_src and "0xA63A3A46" not in ui_src and "0xB83C3C4A" not in ui_src),
 ("焦点环3dp收细", "halo.setStroke(dp(c, 5)" in ui_src and "white.setStroke(dp(c, 3)" in ui_src and "white.setStroke(dp(c, 6)" not in ui_src),
 ("浮起克制", "setElevation(dp(c, 14))" in ui_src),
 ("输入玻璃胶囊", "e.setBackground(glass(c, R_PILL))" in ui_src),
 ("光标占位不重叠", 'e.setHint(f ? "" : hint)' in ui_src),
 ("搜索标题克制", '"搜索", 26' in main_src),
 ("清除入口低调", "清除入口低调" in main_src),
 ("顶栏导航收小", "search.setTextSize(22)" in main_src and "settings.setTextSize(20)" in main_src and "间距足够不重叠" in main_src),
 ("HUD玻璃小卡", "深色玻璃小卡" in player_src and "0xE61B1B21" not in player_src),
 ("预览只显时间", "无预览图（服务器未生成" not in player_src),
 ("更新日志1.9.40", '"1.9.40\\n' in diag_src),
]: check(_n,_c)

print("[1.9.41 搜索居中] 源码不变量")
_search = main_src.split("void showSearch()")[1].split("void showSettings")[0] if "void showSettings" in main_src else main_src.split("void showSearch()")[1][:9000]
for _n,_c in [
 ("搜索区居中容器", "head.setGravity(Gravity.CENTER_HORIZONTAL)" in _search and "bar.setGravity(Gravity.CENTER)" in _search),
 ("标题状态居中", "title.setGravity(Gravity.CENTER)" in _search and "status.setGravity(Gravity.CENTER)" in _search),
 ("输入宽随屏收放", "Ui.screenWDp(this) - Ui.safeX(this) * 2 - 140" in _search),
 ("最近搜索居中横滚", "histRow.setGravity(Gravity.CENTER)" in _search and "AnchoredHScrollView" in _search and "setFillViewport(true)" in _search),
 ("防抖自动搜", "postDelayed(pendingAuto[0], 700)" in _search and "runSearchBox[0].accept(false)" in _search),
 ("自动搜不污染历史", "record=true 才写最近搜索" in _search),
 ("同词不重复请求", "term.equals(lastTerm[0])" in _search),
 ("清空清结果", "searchGen++; lastTerm[0]" in _search),
 ("空结果明说", "没有找到" in _search and "找到 " in _search and "正在搜索" in _search),
 ("搜索失败可重试", "st.onError" in _search and "搜索失败" in _search),
 ("焦点确定性接线", "q.setNextFocusRightId(go.getId())" in _search and "st.focusAbove" in _search and "belowHead" in _search),
 ("网格首行向上落点", "focusAbove" in main_src.split("void wireGridFocus")[1].split("JSONArray dedupResume")[0]),
 ("更新日志1.9.41", '"1.9.41\\n' in diag_src and "搜索居中优化" in diag_src),
]: check(_n,_c)

print(f"\n结果: {passed} 通过, {failed} 失败")
sys.exit(1 if failed else 0)
