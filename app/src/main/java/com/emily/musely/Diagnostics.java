package com.emily.musely;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.net.Uri;
import android.os.Build;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * 诊断包 / 崩溃日志导出。原则：只在用户手动点时生成，只存本地，
 * 不含账号、密码、token、API Key、PIN、服务器地址；不做任何默认上报。
 */
public class Diagnostics {
    // 最近一次播放失败详情（英文异常/MPV 日志只进诊断，不甩给用户看）
    public static volatile String lastPlaybackDetail = "";

    public static final String CHANGELOG =
        "1.9.41\n"
        + "· 搜索居中优化：标题/输入框/搜索按钮/最近搜索整体在电视安全区内水平居中，不再偏左贴边；输入框宽随屏宽收放，结果标题居中、网格保持全宽排布；最近搜索词多时本行横滚不溢出\n"
        + "· 搜索体验：输入停打 700ms 防抖自动搜（半截词不写最近搜索）、同词不重复请求、清空即清结果；状态行明说正在搜索/找到几个/没有找到/搜索失败可重试，空输入点搜索有提示\n"
        + "· 搜索焦点确定性：输入框↔搜索按钮↔最近搜索↔结果网格上下左右显式接线、边缘停住，网格首行向上回最近搜索（无历史回输入框），长按删最近搜索后焦点落相邻词\n\n"
        + "1.9.40\n"
        + "· UI 打磨（电视实拍细节太丑）：搜索页改深蓝黑底（与首页一致），输入框深色玻璃胶囊白描边、占位灰字，搜索/最近搜索胶囊深灰玻璃、焦点白底黑字清晰，清除入口低调，标题字号克制\n"
        + "· 焦点环收细精致：白环 6dp 粗相框改 3dp 均匀圆角+轻发光浮起，全 App 一致（胶囊/面板描边同步收细）；玻璃渐变去蓝紫调\n"
        + "· 输入框光标与占位不重叠：聚焦收起占位只剩光标，失焦为空恢复占位\n"
        + "· 播放 HUD 深色玻璃小卡不压中央暂停，预览卡收小、只显时间不解释；服务器无 Trickplay/章节图时本地后台抽帧预览兜底（5 秒桶缓存节流，转码流除外，拿不到只显时间）；进度条时间胶囊安全区完整不裁\n\n"
        + "1.9.39\n"
        + "· 新增清除历史播放记录（设置→服务器 / 收藏页 / 播放历史页入口，二次确认）：清除服务器继续观看进度与已看标记（电影/单集/视频，分页拉全逐条清，失败条数明说保留），本地继续观看缓存同步清；收藏不动、文件不删\n"
        + "· 搜索页最近搜索可清除：行尾「清除最近搜索」一键清、长按单条删除；焦点胶囊白底纯黑加粗字（实拍白胶囊字发灰看不清）\n\n"
        + "1.9.38\n"
        + "· 焦点环加强（电视近拍：白环粗细不均像两根白条、圆角断裂）：改均匀圆角矩形内嵌描边贴合海报圆角，四边等粗角连续，白环加粗 6dp+暗衬收边（亮海报也看得清）+浮起阴影发光，电视距离一眼看清\n"
        + "· 焦点语言全 App 统一：卡片白环+发光，胶囊/导航/按钮/图标白底黑字+浮起，去掉金边/蓝圈混搭（筛选胶囊、季按钮、选集、播放面板、OSD 图标/中央暂停）\n"
        + "· 继续观看不再一下来就变：列表缓存同步渲染，后台刷新只更新缓存不换正在看的内容，签名不变零重建零闪图；新条目在前、旧条目保序稳定合并；仅播放返回/切服务器/点首页显式刷新才立即更新，焦点移动零刷新\n"
        + "· 进度条焦点明显化（实拍下到进度条看不出选中）：焦点时条加粗、滑块放大发光、当前/剩余时间白底胶囊高亮\n\n"
        + "· 杜比视界 P5 仍绿深查修复：本地 MPV gpu-next 纠色在电视上实测不可靠，不再假装能播——无原生 DV 解码器默认交服务器转码/色调映射保颜色（颜色正确优先于直连，代价是服务器转码画质/占用）；有原生 DV 解码器走 EXO 原生 DV；设置→播放可开「P5 本地纠色直连」自行尝试。profile 识别改拼接字段全匹配；信息浮层显示实际 vo/hwdec/色彩参数与电视 DV 能力\n"
        + "· 影片偏灰回归修复（1.9.37 强设 HDR 目标所致）：MPV 回归默认 SDR 色彩目标，SDR 片原样直出不灰、HDR10 自动色调映射不灰；EXO 的 HDR 色模式只对 HDR 内容开启，SDR 内容不再被套 HDR\n"
        + "1.9.37\n"
        + "· 电视安全区（实拍边缘裁切）：全 App 四边留 overscan 安全边距（横 4% 屏宽/纵 4% 屏高），顶栏/网格/详情/OSD/提示全在安全区内，父容器不裁切焦点放大，放大收至 1.03\n"
        + "· 详情页修复：海报高按右下操作区反推不再压住收藏/已看图标行，标题/简介/徽标不贴边；播放按钮焦点改白底黑字+描边（不再巨大金块贴边），字幕 pill 显示当前字幕名、无轨显示「无」\n"
        + "· 播放 OSD：进度条上移安全区完整可见（滑块整圆、时间/剩余完整），提示在安全区内不裁切；上下键目标区锁死逐级 图标→暂停→进度条→选集（修只能左右遥控不到进度条）\n"
        + "· 杜比视界发绿发紫修复（实拍）：认 Emby 的 VideoRange=DolbyVision 等写法（此前漏认不纠色）；P5/未知 profile 强制 MPV gpu-next 软解保 RPU（硬解帧 RPU 到不了 libplacebo 是发绿根因），EXO 无 DV 解码器自动切 MPV 不硬播；HDR 输出设置真生效（SDR 映射 bt.709 色调映射/HDR 直通 bt.2020，电视不支持 HDR 也映射）；信息浮层显示 DV profile 与色彩通路。P7 仍播 HDR10 基础层+RPU、增强层 EL 未叠加\n\n"
        + "1.9.36\n"
        + "· 首页行/网格滚动跳动修复（电视实拍三段视频）：根源是焦点时 bringToFront 把卡移到行末重排换位——全部去掉，焦点浮起靠阴影，卡序/列位不再漂移\n"
        + "· 锚定滚动：横排行（继续观看/我的媒体/各库行）焦点卡固定左起第二位逐卡平滑滚动，纵向页焦点行固定上方约 30%（栏目题随行可见），上下换行逐行平滑、同列落点；长按连发逐卡重定向不排队飞行、不丢焦点不串行，滚到底/回顶钳制稳定\n"
        + "· 焦点环强可见：继续观看/库卡/海报卡改图片上层 4dp 白环（旧描边被海报盖住看不出选中），标题随焦点变白加粗；放大收至 1.03 不与滚动叠加跳动\n"
        + "· 全 App 焦点/滚动统一（所有页面同问题）：电影/剧集/库内筛选胶囊上下逐视觉行、最后一行向下进网格首卡、网格首行向上回上次胶囊，筛选变更网格保高不塌陷、焦点落首卡不飞行；收藏/历史/详情演员选集推荐/资源行上下同列确定性接线；设置左导航上下逐项、右列表上下逐行左回导航右进首行；播放选集条/右侧面板/播放设置抽屉、服务器切换/音轨字幕面板全部锚定平滑滚动+链式焦点，面板焦点金描边与选中白底可辨\n"
        + "· 滚动时抑制鼠标悬停抢焦点（滚动中及停后 150ms 内不抢），遥控与静止鼠标不再打架\n"
        + "· Apple TV 式丝滑：焦点卡 1.05 倍平滑放大+过冲曲线落定、阴影浮起不跳变，方向键即时响应、长按连发匀速逐卡重定向，边缘停住轻微回弹，上下换行同列、纵向滚动与焦点同步锚定\n"
        + "· 网格分页不跳位：顶部整行回收补偿 scrollY、焦点恢复等布局完成再落，逐格逐行焦点卡完整可见；焦点移动不触发数据刷新/图片重载，海报不闪不黑不串图\n\n"
        + "1.9.35\n"
        + "· 首页导航修复（电视实拍）：当前页深灰胶囊与焦点胶囊并存分不清——改状态唯一，当前页深灰胶囊白字、焦点白底黑字、焦点优先只出一种胶囊，普通项无背景清掉剧集/收藏上下横线残影，导航字号间距收紧不放大压邻项\n"
        + "· 首页焦点确定性：顶栏左右逐项、向下落继续观看首卡，各行左右逐卡、上下同列落相邻行、首行上回首页；我的媒体行补接线（此前漏接靠几何乱跳），向下不再丢焦点/落屏外，继续观看可正常选择\n"
        + "· 继续观看不再乱变：加最近播放稳定排序，同剧多集只留最近一集去重，刷新后原卡消失落首卡不丢焦点\n"
        + "· 播放 OSD 焦点修复（电视实拍）：方向下此前写死打开选集、电影无选集焦点困在右上图标行——改逐级路径 图标行左右逐个→向下中央暂停→向下进度条（左右 seek/OK 暂停）→向下选集条，向上逐级回图标行；唤出默认中央暂停、隐藏清焦点不乱跳；提示移到进度条上方不与网速重叠\n\n"
        + "1.9.34\n"
        + "· 历史/收藏页左右切换错乱修复：焦点改确定性顺序（FocusLogic 下标算术接线，不靠系统几何寻焦猜测）——网格左右逐格行首尾停住不绕行、上下逐行末行不满落末卡、首行上接上一页/末行下接加载更多；收藏分组/首页横排行左右逐卡边缘停住不串组；筛选胶囊组内逐个切换\n"
        + "· 修三处错乱源：追加页此前从新行起排与上一页末行列位错开、顶部逐卡回收抽成残行余卡左移不对列（改补满末行+整行回收校准窗口）；720p 列数与卡宽计算不一致行溢出屏外（统一 effectiveGridCols）；鼠标静止时页面滚动卡片滚入指针下抢焦点（改指针真移动才悬停聚焦，不与遥控打架）\n\n"
        + "1.9.33\n"
        + "· 音画还是慢（MuMu 实测浮层：getLatency 127ms/未上报 63ms/自动量 0/avsync 0）：死区 120→25ms，未上报真补偿，不再被死区吃光\n"
        + "· 模拟器检测（MuMu/网易/goldfish/vbox 等强特征，真机电视不误判）：宿主机音频链路延迟不上报是慢的大头，自动补偿加宿主估算默认 350ms（设置→音频可调/可关，浮层明示），手动校准仍可覆盖；真机不加此估算\n"
        + "· 非直通强制 s16 输出（6ch 也不放行 float），模拟器默认立体声下混、真机按声道设置；浮层改读 AO 实际输出参数（此前误读解码格式 floatp）\n"
        + "· 信息浮层下移到 OSD 标题之下不叠字；更多面板音画校准置顶，当前值+来源一行看清\n\n"
        + "1.9.32\n"
        + "· 设置左导航修复：十个分类按屏高自适应行高/间距/字号一屏全部可见（关于不再被截断），极小屏导航可滚动且焦点自动滚到可见，底部留安全边距\n"
        + "· 选中分类改深灰底白字粗体（此前黑字压深灰看不清），聚焦白底黑字与选中态明确区分；右内容底部留白加大，最后一行完整可见\n\n"
        + "1.9.31\n"
        + "· 儿童库选电影为空老问题：分类查询改四策略回退真查（ParentId 严格类型→AncestorIds 放宽含 Video→全类型扫描本地分类→子文件夹逐个递归），混合库电影被索引为 Video、视图 ID 不下钻、嵌套文件夹都不再漏查；分类入口全部/电影/剧集始终显示\n"
        + "· 空结果给诊断（库类型+本库类型构成+各策略结果），不再武断断言剧集库\n"
        + "· 筛选胶囊收紧（更小胶囊/行距），地区与年份各占一行横滚不再挤一行溢出\n"
        + "· 设置改左分类导航+右内容（通用/服务器/界面/播放/音频/字幕/弹幕/网络/备份与缓存/关于），不再一条长列表滚到底；服务器分类靠前，退出登录/添加服务器在该分类顶部一屏可见，分类记住上次位置\n\n"
        + "1.9.30\n"
        + "· 字幕自动对齐：字幕样式面板新增语音检测对齐外挂字幕（能量 VAD 自研，置信度低不套用）\n"
        + "· 弹幕 GPU 硬件层渲染，同屏上限按帧时自适应 60-120 条\n"
        + "· 多路 Range 预取（设置-播放，默认关）：本地代理 4 路分片+稀疏缓存加速起播/seek\n"
        + "· 双语字幕合成打磨（副字幕小一档+底衬+避让）；倍速保音调两内核确认\n"
        + "· 主题新增极简黑白/浅色；120Hz 高刷滚动适配；鼠标/触控拖拽快进与音量\n"
        + "· 本地文件夹浏览；自动更新按架构选包+哈希校验后安装\n\n"
        + "1.9.29\n· 上架安全止血：签名口令移出构建脚本改环境注入；banner 重做 Musely（去旧名裁切）、图标补 TV 尺寸+自适应图标；诊断/崩溃导出完整 URL 脱敏（弹幕 token 路径段不再残留）；token/服务器列表/WebDAV 与代理/AI/TMDB 等凭据改 Keystore AES-GCM 加密存储（旧明文自动迁移），关闭系统备份；PIN 改每安装随机盐哈希（旧 PIN 验证通过自动升级）；证书放宽只限用户填写的服务器，弹幕/AI/TMDB/更新永不放宽，MPV 证书降级不再静默；token 头改 origin 严格比对防仿冒域名；http 登录明文警告；首启隐私弹窗+同意版本，隐私文本补弹幕/AI/WebDAV/IPTV/代理/设备 ID 流向，弹幕/AI 首次使用单独告知；构建分 personal/release 形态，release 无预置弹幕地址/AI 源、设置只显示已配置；删应用语言假选项；备份白名单补弹幕/音画/HDR 设置\n"
        + "1.9.28\n· 音画不同步半秒攻坚（所有片声音比画面慢约 500ms，系统性输出链路延迟）：自动补偿默认开——按实际播放形态实测 AudioTrack 输出延迟（getLatency 减探针缓冲）+路由设备估算（蓝牙/ARC），死区 120ms 内不补偿（正常设备零偏移），上限 600ms，量由测量决定不拍固定数；手动校准改全局总量记忆（此前按音轨编码记，换片就丢），大步 100ms+细步 25ms 双档，重置回自动补偿；修 EXO 真 bug：起播延迟为 0 时不套偏移层，播放中手动校准在 EXO 下根本不生效，现在恒套（零延迟原样透传）；MPV 输出形态对齐：audio-format=s16、立体声设置时 mpv 内下混成立体声（此前 float 5.1 直出电视 HAL，延迟大且不可控），直通不受影响；符号全链路核实（负=音频提前，两内核统一，SyncLogic 单测锁死）；弹幕并发 110→60 降载排除帧时干扰（弹幕非根源，问题早于弹幕）；信息浮层全诊断：生效延迟+来源、实测 getLatency/探针缓冲/未上报、路由设备、AO/hwdec/实际输出格式声道、audio-delay 回读，截图可判断补偿量对不对\n"
        + "1.9.27\n· 音画还有点不同步审计（对照 mpv 官方默认与 mpv-android 原厂）：删 1.9.23 外部建议里偏离官方默认的三项——audio-wait-open=0.5（官方默认 0，人为推迟音频起点）、audio-buffer=0.15（官方默认 0.2，缩小 AudioTrack 缓冲）、video-sync-max-video-change（默认值且 audio 同步模式下惰性）；加 mpv-android 原厂 profile=fast（此前无 profile 走桌面默认重缩放，电视每帧渲染超时丢晚帧）、display-fps-override 真实刷新率、ao=audiotrack,opensles、audio-set-media-role、opengl-es；硬解自动档对齐 mpv-android 的 mediacodec,mediacodec-copy；demuxer 上限对齐 64M/低端 32M；删动态 readahead 运行时改参；手动校准步进 100→25ms 细调（默认仍零偏移，绝不盲调）；信息浮层加 MPV 诊断行（AO/audio-delay/音轨编码声道采样率/实际与容器 fps/显示 Hz/丢帧/缓冲秒），截图可定位；声音慢一点的方向与删 audio-wait-open 人为推迟音频起点一致，不做固定偏移盲调，手动校准保留\n· 新增弹幕（Emily 主动要求，推翻此前不要弹幕）：弹弹play 兼容 API（预填她给的地址，设置→弹幕可改），播放自动按文件名/剧名季集/片名年份匹配拉弹幕，失败静默不打扰，更多面板可开关与手动搜索选番剧/集；滚动/顶部/底部三模式+颜色，单 Canvas 自绘 30fps、轨道避让、密度抽稀与并发上限，不拖累音画；设置新增弹幕分类（开关默认开/API 地址/不透明度/字号/速度/显示区域/密度）\n"
        + "1.9.26\n· 登录代码深查：与 Wiby 1.9.12 能进的包逐项对比，身份字符串本已逐字一致，剩余差异两处全修——设备 ID 此前是 nameUUIDFromBytes 的 v3 UUID（当年随机 v4 格式），改稳定派生但置 v4 格式位且未登录时强制换新（旧 ID 连试失败可能已被网关标记）；去掉 1.9.22 起登录前多发的公开信息探测 GET，恢复当年单 POST 请求序列；账号密码去首尾空格；诊断回显设备 ID 尾号\n"
        + "1.9.25\n· 登录一次性恢复 Wiby 时期能进的身份原样：UA/Client/Device/Version 双授权头、body 只 Username+Pw，只提交一次不烧登录防护次数；应用名仍 Musely，只是发给服务器的协议身份回到它认的那套\n"
        + "1.9.24\n· EdgeOne 线路登录被拒：公开接口能通、登录回 Unauthorized（Server:TencentEdgeOne），是 CDN 后网关拦登录非连不上；改官方 Emby 登录格式——只发 X-Emby-Authorization（Emby scheme，不再双发 Authorization）、离散 X-Emby-Client/Device 头+query、body 按官方语义 Pw=明文/Password=SHA1/PasswordMd5=MD5（旧版把明文塞进 Password）；最多 3 次提交防登录防护封 IP，429 明说等一小时\n" + "1.9.23\n· 登录仍 401 再修：标准双授权头→仅 Authorization 头+官方最小 body→备用路径（/emby、/mediabrowser）→密码去空格多路尝试（最多 4 次防锁号），POST 重定向手动跟随，设备名用真机型号；失败回显公开信息与每路状态码诊断，截图可分辨服务器侧账号/设备/客户端限制\n· 旧名全清：文件名/主题/线程名/备份名/测试文件统一 Musely（备份恢复兼容旧 *-settings.json；PIN 哈希盐变更，旧 PIN 需重设）\n· MPV 参数优化：demuxer 缓存精细化（80M/30M/回读20s，低内存档减半）、硬解顺序按设备分档+hwdec-codecs、自动线程、framedrop=vo、软解 bilinear/硬解 spline36、网络重连增强、audio-buffer 0.15 小值、属性观察减 JNI 轮询、销毁顺序、动态 readahead\n" + "1.9.22\n· 登录 Unauthorized 修复：登录前无凭据探测公开信息自动定根路径（/emby 子路径线路自动识别）；失败提示改为可分辨的网关/设备限制说明\n" + "1.9.21\n· 登录 401 修复：卸载重装后重新登录被拒——设备 ID 改由 ANDROID_ID 派生（重装不变，不再被公益服当新设备限登）；登录多路兜底（标准头→仅 X-Emby 头+Pw/Password 双字段→密码去首尾空格，最多 3 次防锁号）；失败回显服务器原文（密码错/设备超限/客户端被拒可分辨）；输入框关自动建议防改字；登录页 W 字标改 M\n" + "1.9.20\n· 播放管线大改（参考官方 Emby，多次补丁没解决后推倒重来）：默认 MPV 内核（Cuvee 同路线，libavformat 时间戳+libass 字幕，AC3 5.1(side)/ASS/PGS 原生；EXO 保留可切，Android 7 自动 EXO）；官方顺序起播——先 PlaybackInfo 协商，Direct Play 用 stream.容器?Static=true 原文件直连，Direct Stream 服务器改封装只在不能直连时用（此前优先 remux 是音画慢+卡嫌疑源）；删投机抢跑、路线记忆、服务器转 AAC、自动改选 AAC 轨、强制下混、自定义音频时钟（默认零偏移，只认手动校准）、SimpleCache 磁盘缓存、下一集预取、起播字幕/Trickplay 预载（延后 12 秒/scrub 按需）；EXO LoadControl 与音频链、MPV demuxer 全回原厂默认；一次性清旧内核选择/路线记忆/实验延迟值；包名去旧名改 com.emily.musely（需卸载旧版重装并重新登录，设置不保留）\n" + "1.9.19\n· 外挂字幕报错+对不上台词+卡：选服务器字幕轨先解除缓存字幕接管（此前选轨被 extSubActive 挡住不生效、走下载兜底报错）；外挂 ASS 按原格式取流不强转 srt、EXO 不再挂 ASS sidecar 改下载自绘（sidecar 加载失败拖垮播放+自愈重建致卡），只挂想要的一条 srt/vtt sidecar；服务器已有文本字幕时缓存/AI 字幕不再自动覆盖（别的版本台词对不上），缓存时间轴超片长弃用；字幕偏移按条目记忆不串片；双语/副字幕认当前媒体源的文本轨（此前误报无文本轨）；高码率（>20Mbps）不写磁盘缓存、缓冲按约48MB封顶，章节图预取延后减抢带宽\n" + "1.9.18\n· 很卡修复：1.9.17 对 AC3/EAC3 5.1(side) 强制服务器真转码，等于把 HEVC 视频重编码成 H.264，服务器跟不上必卡；改回 DirectStream remux（视频直通拷贝、只把音频转 AAC），无 remux 地址时直连本地解+按编码补偿，绝不重编码视频；已转 AAC 时不再挂多声道下混处理器，少一层音频处理\n" + "1.9.17\n· side 音轨问题：同片手机端 3 条轨（EAC3 5.1(side) 普通话/粤语 + AAC 立体声），Musely 只列服务器元数据 2 条同名 AC3(side) 且都标默认——认 Title 方言区分普通话/粤语、DDP 识别为 EAC3、默认轨只认第一个；立体声输出时优先 AAC 立体声轨（服务器列表有就协商选，元数据缺失时按 EXO 实际枚举选，FFmpeg 解复用思路）；5.1(side) 转 AAC 只认真转码地址，DirectStream 换容器拷贝音频不再冒充已转；全自研：代码全自写，类名统一 MuselyDeviceProfile\n"
        + "1.9.16\n· AC3 5.1 声音慢（实测 TrueHD 正常、AC3 慢）：多声道 AC3/EAC3 不再直连本地解码，改走服务器音频转 AAC+视频直通（同 TrueHD/DTS 通路）；立体声 AC3 不受影响；杜比视界/音频直通/本地文件仍直连并保留提前补偿；信息浮层片源行显示转AAC通路\n"
        + "1.9.15\n· 按片源查音画（有的正常有的慢）：AAC/AC3/EAC3 硬解片源零偏移信原厂时钟；TrueHD/DTS/多声道FLAC 等软解音频片源改走服务器音频转 AAC+视频直通，绕开本地软解时间戳漂移（杜比视界/直通/本地文件不走此路，服务器不支持转码回退直连）；手动校准按音轨编码单独记忆互不污染；信息浮层显示片源音轨分类与路线\n"
        + "1.9.14\n· 回滚低延迟音频通路（1.9.13 实测没用还卡）；音画另想：EXO 非直通立体声模式强制 PCM 下混（多声道直出电视/模拟器时钟异常嫌疑源，对标 openemby_tv/Lumy 调用思路），默认提前 400→200ms+设备补偿，手动 ±100ms 校准保留\n"
        + "1.9.13\n· 改名 Musely（包名不变，覆盖安装不丢登录设置）\n· 音画不同步再修：实测提前300ms声音仍慢、归零更慢，默认提前加大到400ms+设备补偿（蓝牙/ARC/HAL）；EXO 走低延迟音频通路（FLAG_LOW_LATENCY）；音频面板校准改 ±100ms 大步连点实时生效；信息浮层显示输出延迟探针\n"
        + "1.9.12\n· 音画不同步深查（调用问题）：默认音频提前 300ms+设备补偿本身就是人为音画差，两内核共用同一假值所以调多少都一样——取消全局假偏移，默认延迟归零信原厂时钟（同 Cuvee/Lenna/Capy），实验期写死的手动值一次性清掉；EXO 回到 Media3 原厂音频处理器链（空链绕过时间戳换算）、MPV 回到原厂同步选项；欠载不再 seek 重同步；刷新率匹配默认关；信息浮层新增音画诊断（延迟/avsync/丢帧/欠载），手动校准改 ±50ms\n"
        + "1.9.11\n· 设置功能按 Cuvee 图顺序：通用（应用语言/首页大海报）→播放（连续播放仅剧集/播放速度标准/快进快退15s/自动跳过片头片尾/HDR输出/音频直通）→字幕（首选语言自动/文字大小/文字颜色/加粗文字/AI字幕）→网络（显示实时网速/播放缓存自动/代理跟随系统）→关于（版本/自动更新/使用条款/隐私政策/开源许可），不加会员；Musely 其余设置续排在对应大类下；播放更多面板同序（播放→字幕→网络）\n"
        + "1.9.10\n· 首页按 Cuvee 图：继续观看→我的媒体→各库分类海报行（库名标题、海报下标题+年份，逐库串行加载不顶卡）；设置按 Cuvee 图：左大齿轮、右半屏单列滚动（通用/播放/字幕/网络/关于，标签左值右灰），不加会员；详情页按图：居中海报+模糊背景+左下信息+右下图标大播放胶囊；图标换播放器样式（播放三角+进度条）\n· 播放卡优化：EXO 缓冲以时长为准（高码率不被字节上限截断）、回退 back buffer、下一集预取等缓冲健康再跑、图片预加载让路、Wake/WiFi 锁防休眠断流、MPV 快退缓存；Turbo 详情预热（海报聚焦预取详情，点开即刻渲染）\n"
        + "1.9.9\n· 按 Cuvee 原图全重做：首页去 Hero 轮播、去旧字标金胶囊，顶栏搜索左/导航居中/设置右（深灰选中胶囊），首页只留继续观看（标题剩余在卡外）+我的媒体（只有库名）；播放 OSD 左上标题、右上网速 MB/s+音轨/字幕/版本/更多图标、中央暂停圆、底部细白进度条，去底部控制栏和技术信息行\n"
        + "1.9.8\n· Cuvee 对标续：搜索左边大图标（Cuvee）；进度条鼠标拖动 seek、键鼠+遥控器全适配；电影/剧集全部聚合+筛选面板（排序/年代/类型/状态）；收藏按电影/剧集/单集分组；资源按媒体库/文件/IPTV 分组；详情全屏背景+演员圆形+同类推荐；播放 OSD 网速/音轨/字幕/版本面板（多版本可切换保留进度）\n"
        + "1.9.7\n· 去掉顶栏数量字，顶栏更清爽；服务器图标换 Emby 风格自绘绿标；Cuvee 对标：搜索左大图标、顶栏无胶囊底、设置左大齿轮（复用 mpv/Media3/libass 开源组件思路）\n"
        + "1.9.6\n· 服务器切换玻璃弹窗：Lenna 式圆形图标+服务器名，当前项金色胶囊+勾选，焦点白底\n"
        + "1.9.5\n· 回滚 1.9.4 致卡小缓冲：EXO/MPV 音频缓冲、起播缓冲、时钟钳制恢复，性能优先\n· 保留默认提前 300ms+设备自动补偿；顶栏左上显示电影/剧集总数\n· Lenna 对标：首页顶栏服务器切换、海报集数角标、OSD 实时网速、字幕面板双语开关、右侧面板版本/音轨/字幕统计头\n"
        + "1.9.4\n· 电视真机音画延迟：默认音频提前加大到 300ms，并按输出设备（蓝牙/ARC/HDMI/HAL 缓冲）自动补偿\n· EXO 音频缓冲缩小、MPV ao 缓冲 200ms→50ms，音频主时钟单调化（移植 KSPlayer 同步模型，GPL-3.0）\n"
        + "1.9.3\n· 首页 Hero 顶部裁切修复（高度收紧、进首页滚回顶部）\n· 点播放加载提速：直达播放器、投机直连并行协商、快速通道、起播缓冲减半\n"
        + "1.9.2\n· 声音慢一点点：默认音频提前 150ms（EXO/MPV 两内核），手动校准保留\n"
        + "1.9.1\n· 按 Lenna/KSPlayer 思路：音频主时钟、硬解优先、不做漂移自动校准污染\n· 起播清旧校准污染值，默认延迟归零，手动步进 100ms\n"
        + "1.9.0\n"
        + "· PGS 图形字幕修复：详情选/默认 PGS 时自动切换 MPV 内核渲染并提示，不再 EXO 选了不出字；播放内字幕面板与详情一致列全部服务器轨道（PGS/ASS 外挂等）单选，切换真生效\n\n"
        + "1.8.8\n"
        + "· 顶栏电影/剧集改全库聚合：跨所有媒体库服务器真查并显示总数（如 18398 部电影），排序/状态/类型/年份筛选与分页照常；库内分类仍只查本库\n\n"
        + "1.8.7\n"
        + "· 所有影库分类恢复始终显示全部/电影/剧集，不再按库类型隐藏电影入口；选电影仍服务器真查本库，查不到明说\n\n"
        + "1.8.6\n"
        + "· 影库分类改服务器真查本库（电影/剧集 IncludeItemTypes 递归查询），不再用本地扫描子集判定，电影不会被扫描上限/分页误杀\n"
        + "· 剧集库分类只显剧集并明说、电影库只显电影；扫描分页去重、上限放宽，地区筛选仍本地真过滤\n"
        + "· 音画同步修复：EXO 音频改 MediaCodec 优先（FFmpeg 只兜底，治软解缓冲漂移）、默认音频提前 50ms 补偿\n"
        + "· 音频面板可手动校准延迟 ±50ms 并记忆（EXO/MPV 实时生效）；MPV 漂移自动校准、EXO 欠载自动重同步\n\n"
        + "1.8.5\n"
        + "· 继续观看横卡统一 16:9 同尺寸（此前被海报固有尺寸撑成大小不一），我的媒体库卡文字不再被海报遮挡\n"
        + "· 影库筛选胶囊不再重叠溢出；排序/筛选改本地真排序，评分排序不误杀内容\n"
        + "· 海报加载提速：可见图优先于预加载、同图等待不堵线程池、带 tag 地址+失败回退，不再黑卡\n\n"
        + "1.8.4\n"
        + "· 紧急修复 1.8.3 打开即崩溃：顶栏搜索按钮被重复添加导致首页构建异常\n"
        + "· 启动兜底：首页构建异常不再崩进程，给重新加载/重新登录入口；异步回调异常隔离\n\n"
        + "1.8.3\n"
        + "· 退出播放返回该片详情页（进度刷新、焦点回播放按钮），不再直接回首页\n"
        + "· 首页继续观看/Hero 直播退出开对应详情；连播切集退出回当前集详情\n"
        + "· IPTV/本地/下载/直播退出回来源页；播放中进程被杀重建也能落回详情\n"
        + "· 首页新增「我的媒体」库卡行（库名+叠放海报+作品数），顶栏加电影/剧集/资源入口\n"
        + "· 继续观看改横版卡带剩余分钟点按续播；玻璃拟态升级（低性能设备自动降级）\n\n"
        + "1.8.2\n"
        + "· 修复首页偶发内存不足崩溃：图片按显示尺寸严格降采样、单图像素上限、缓存按堆封顶并提前释放\n"
        + "· 背景图请求限宽、解码内存不足时自动清缓存降档重试不崩，崩溃提示改中文\n\n"
        + "1.8.1\n"
        + "· 下线内置在线字幕多源搜索（结果不准），保留内嵌/外挂/双字幕与样式偏移校准\n"
        + "· 服务器卡片：实测延迟（颜色分级）、电影/剧集/单集统计、上次连接，可刷新\n"
        + "· AI 翻译修复：可直接翻译内嵌/外挂文本轨，编号解析容错，进度与失败保留原文\n\n"
        + "1.8.0\n"
        + "· 杜比视界 P7：EXO 直连 HDR10 基础层、MPV gpu-next 处理，详情如实标注（非完整 P7）\n"
        + "· SOCKS5 账号密码认证（API/图片/下载/EXO，MPV 经本地桥，不静默直连）\n"
        + "· scrub 预览增强：Jellyfin Trickplay 瓦片图，Emby 章节图取最近并标注时刻\n"
        + "· TMDB 预告与多平台评分：设置填自己的 Key 即启用，无 Key 不显示不编数据\n"
        + "· 影库/IPTV/收藏/搜索/历史滑动窗口分页回收，大库不卡不爆内存\n"
        + "· 页面栈深度上限与旧页图片释放，首页行序稳定，影库筛选后台计算\n\n"
        + "1.7.0\n"
        + "· 起播投机直连：服务器已声明可直连/有成功路线时抢跑播放，PlaybackInfo 并行协商\n"
        + "· 主线程降频：MPV 状态快照缓存、纯播放 tick 降频，遥控与字幕不受影响\n"
        + "· 海报卡 View 池回收：筛选/搜索/刷新重建网格复用卡片，焦点语言全 App 统一\n"
        + "· 720p 小屏适配：Hero/详情背景/标题按屏高收缩；低内存图片缓存降档按目标尺寸解码\n"
        + "· 在线字幕五源并行搜索，新增 assrt（需自备免费 token）；下载大小上限防异常包\n"
        + "· 首页继续观看自动刷新：播放返回/回前台即时更新，不重建整页\n"
        + "· 修复图片请求给第三方地址带 token 头（台标等外泄风险）\n\n"
        + "1.6.1\n"
        + "· 预告片：服务器有远程/本地预告才显示入口，本地与直链走播放器，YouTube 交系统应用\n"
        + "· 整季下载：季页一键整季（跳过已下载/STRM 并汇总）、单集长按下载、集卡下载状态\n"
        + "· 下载列表自动刷新进度，可取消保留断点续传\n"
        + "· 在线字幕接服务器字幕搜索，每源状态分开报告（有结果/无结果/未配置/未填Key）\n"
        + "· 已下载/已翻译字幕缓存回读：同集重播不重复请求、不重复翻译\n"
        + "· 评分标注来源为服务器评分，不冒充 IMDb/烂番茄；起播字幕与协商并行预取\n"
        + "· 修复长按 scrub 可落片尾跳集、章节刻度切集串扰、切集旧字幕残留\n\n"
        + "1.6.0\n"
        + "· 全量自审修复：影库筛选结果翻倍、错误页骨架屏卡死、设置页重复压栈\n"
        + "· 长按快进加速 scrub 预览（章节缩略图+目标时间，停顿才 seek，返回取消）；进度条章节刻度\n"
        + "· STRM 远程源直链播放；内嵌文本字幕可作副字幕（双字幕）\n"
        + "· 离线下载可取消、断流不假完成、索引原子写、不再落盘含令牌地址\n"
        + "· 图片缓存真清除（内存+磁盘）、200MB 配额淘汰、同图去重、缓存键去令牌\n"
        + "· 诊断包/备份白名单脱敏；关字幕只管本次；显式选轨优先；音频直通声明真生效\n"
        + "· 剧集全看完给「从头播放」；缓冲 10 秒档、画面比例 5 档设置与播放器一致\n\n"
        + "1.5.0\n"
        + "· 奈飞式视觉：纯黑底、Hero 全屏沉浸大图+精选眉题、顶栏极简文字导航\n"
        + "· 海报卡评分玻璃徽标、继续观看进度条、焦点放大预览；栏目金色竖线标题\n"
        + "· 详情页电影感排版、设置左栏玻璃卡、播放面板玻璃拟态滑入、进度条品牌金\n"
        + "· 加载骨架屏替代文字、图片淡入、Hero 预加载下一张且焦点时暂停轮播\n"
        + "· 焦点记忆（返回原地）、首页双击返回退出、低内存自动清图片缓存\n\n"
        + "1.4.4\n"
        + "· 起播一次到位：记住上次成功路线（内核/绕缓存/解码），同集/同剧同编码直接走，失败自动失效\n"
        + "· 修复预缓冲缓存根因：字幕与视频不再共用缓存 key、转码流不进缓存、预取取消不再落空\n"
        + "· 自愈静默化：自动重试/切内核只显示「正在准备播放…」，全部失败才弹错误卡\n"
        + "· 播放沉浸式全屏隐藏系统栏；OSD 标题去重，只留左下剧名+S1E1+集名\n\n"
        + "1.4.3\n"
        + "· 修复 MPV 回退黑屏：内置 CA 证书库（此前 HTTPS 直连校验必失败）、补请求头\n"
        + "· MPV 失败分级重试：软解→gpu-next→证书放宽明示；EXO FLAC 优先 FFmpeg 软解\n"
        + "· 修复缓存并发报错：异常自动绕过缓存直连、预取可取消、清缓存正确释放\n"
        + "· 播放错误改居中卡片（重试/切内核/返回），详情进诊断包\n"
        + "· UI 视觉重构：统一字号间距圆角、焦点白底黑字、海报/Hero/面板质感\n\n"
        + "1.4.2\n"
        + "· 添加资源地址智能识别：粘贴完整 URL 自动剥协议/端口并回填，支持域名:端口、IP、IPv6、子路径反代\n"
        + "· 未填密码保存前明确提示，不再误报 401；手机助手添加同样智能识别\n\n"
        + "1.4.1\n"
        + "· AI 字幕翻译预置免费源（Index-Translate），开箱可用，可改/清空/恢复默认\n"
        + "· 翻译限流/服务端错误自动退避重试，失败保留原字幕\n\n"
        + "1.4.0\n"
        + "· 新增 MPV 内核（Android 8.0+），设置/播放中可切换，EXO 失败自动切 MPV 直连\n"
        + "· 解码模式：自动（硬解优先失败软解）/仅硬解/仅软解，显示当前实际解码器\n"
        + "· 修复黑屏播不了：DeviceProfile 按本机解码能力声明，失败自动换会话/清缓存/从头重试\n"
        + "· 影库筛选重做：类型/地区/年份只列本库实际值，胶囊直选，无结果一键清除\n"
        + "· 详情页音轨/字幕改按钮+右侧单选面板，去掉长列表\n"
        + "· 关于页：更新日志、检查更新（可配置源）、诊断包与崩溃日志导出\n"
        + "· 审计修复：转码续播位置、MPV 缓冲误判、5.1 直连、双字幕同轨双行、后台恢复播放\n\n"
        + "1.3.2\n"
        + "· 卡皮巴拉式播放 OSD 与右侧面板、选集横排\n"
        + "· AI 字幕翻译（自备 API）、隐藏资源 PIN、手机扫码配置\n"
        + "· FFmpeg 音频软解（DTS/TrueHD）、SOCKS5 代理\n\n"
        + "1.3.1\n"
        + "· 添加服务器不再掉线、Hero 背景图修复、设置双栏分类\n"
        + "· 内置在线字幕多源聚合、影库分类排序、详情页清爽版\n\n"
        + "1.3.0\n"
        + "· Jellyfin、IPTV、双字幕、离线下载、预缓冲缓存、主题切换";

    public static final String TERMS =
        "Musely 使用条款\n\n"
        + "1. Musely 是个人媒体播放客户端，仅连接你自己添加的 Emby / Jellyfin 服务器，不提供任何影视内容。\n"
        + "2. 请只播放你有权访问的内容；服务器账号与内容合规由你自行负责。\n"
        + "3. 软件按现状提供，不保证在所有设备/服务器上无故障；播放、转码与字幕效果取决于服务器与网络。\n"
        + "4. 开源组件遵循各自许可证（见设置→关于→开源许可）；GPL 组件分发时提供对应源码。\n";
    public static final String LICENSES =
        "开源许可证\n\n"
        + "Musely 音画同步模型移植自 KSPlayer（Lenna 所用播放内核）\n"
        + "KSPlayer © kingslay，项目地址 https://github.com/kingslay/KSPlayer\n"
        + "KSPlayer 采用 GNU General Public License v3.0（GPL-3.0）授权。\n\n"
        + "按 GPL-3.0 义务：Musely 随附完整许可证文本（应用内 assets/GPL-3.0.txt，"
        + "工程根目录 LICENSE），并提供对应完整源码（随 APK 一同交付的源码包）；"
        + "分发 Musely 时必须同时提供源码并保留本署名与许可证，不得闭源分发。\n\n"
        + "其他组件：AndroidX Media3（Apache-2.0）、libmpv/FFmpeg（LGPL/GPL，见各自项目）。";

    public static final String PRIVACY =
        "隐私说明\n\n"
        + "· Musely 不做任何默认数据上报，没有统计、广告或追踪 SDK。\n"
        + "· 服务器地址、账号 token（Keystore 加密存储）、设置、观看统计、崩溃日志只保存在本机，"
        + "应用已关闭系统备份，卸载即删除全部本地数据。\n"
        + "· 登录与播放请求只发往你自己添加的 Emby / Jellyfin 服务器；登录时会发送设备 ID"
        + "（由设备标识派生的稳定 ID，用于服务器识别设备）与客户端名称/版本。\n"
        + "· 弹幕：开启后，播放时把片名/季集/文件名发往你配置的弹幕 API 地址匹配弹幕；"
        + "不发送服务器账号与 token。设置→弹幕可关闭或改地址，首次开启前会单独告知。\n"
        + "· AI 字幕翻译：点翻译时字幕文本发往你配置的 AI 接口；未配置不请求，首次使用前会单独告知。\n"
        + "· TMDB 预告/多平台评分只在你填了自己的 TMDB/OMDb Key 后才请求对应服务（只发作品编号）。\n"
        + "· IPTV/EPG、WebDAV 备份只连接你填写的地址；WebDAV 备份内容为设置（不含账号 token），"
        + "恢复/删除由你控制。代理只按你的配置转发请求，代理凭据加密保存在本机。\n"
        + "· 检查更新：配置了更新源且开启自动更新时，启动后自动检查一次；也可手动检查。"
        + "只请求你配置的更新源地址，不自动下载安装。\n"
        + "· 诊断包/崩溃日志只在你手动导出时生成，完整 URL、账号密码/token/API Key/PIN 均已脱敏，"
        + "是否发送、发给谁由你决定。\n"
        + "· 手机配置助手只在局域网临时开启（5 分钟），不经过任何外部服务器。\n"
        + "· 删除路径：退出登录删除本机 token；设置里可清除缓存/观看统计；卸载删除全部本地数据。";

    // 白名单脱敏：只放行已知安全的设置键（黑名单曾漏 iptvPlaylists/代理/WebDAV/更新源等含凭据键）
    private static final java.util.Set<String> SAFE_KEYS = new java.util.HashSet<>(java.util.Arrays.asList(
        "maxBitrate","playMode","defaultSpeed","seekSec","playerKernel","exoFallbackMpv","decodeMode",
        "autoNext","resumeOn","subDefault","subLang","subSize","subBottom","subColor","subBg","audioLang",
        "audioChannels","skipIntroSec","skipOutroSec","sleepTimer","resizeMode","subOffsetMs","gridCols",
        "showResumeRow","latestLimit","showCarousel","showFavoritesRow","showLatestRows","audioPassthrough",
        "frameRateMatch","bufferSec","exitWhenFinished","subOutline","bootStart","screensaver","theme",
        "cacheQuotaMb","sub2On","sub2Size","sub2Color","subFont","osdInfo","lowPerf","noAnim",
        "ignoreCert","proxyType","ffmpegAudio","dvP7Direct","rememberAudioTrack","rememberSubTrack","badgeWatched",
        "badgeEpisodes","watchSeconds","watchCount","watchFinished",
        "danmakuOn","danmakuOpacity","danmakuSize","danmakuSpeed","danmakuArea","danmakuDensity",
        "syncAutoComp","audioDelayMs","hdrOutput","autoNextMode","homeBigPoster","autoUpdate"));
    static boolean isSensitiveKey(String k) { return !SAFE_KEYS.contains(k); }
    // 文本擦除：URL 主机、api_key/token 参数、Authorization 头一律抹掉
    static String scrub(String t) {
        if (t == null) return "";
        // 完整 URL 一律抹除（含路径段：弹幕 API 的 token 就在路径里，
        // 只抹主机名会把 token 留在诊断/崩溃导出里）
        return t.replaceAll("(?i)(https?|socks5|rtsp|rtmp)://\\S+", "<已脱敏URL>")
            .replaceAll("(?i)(api_key|apikey|token|password|passwd|secret|key)=[^&\\s]+", "$1=<已脱敏>")
            .replaceAll("(?i)(X-Emby-Token|X-MediaBrowser-Token|Authorization)\\s*[:=]\\s*\\S+", "$1=<已脱敏>");
    }

    public static String versionName(Context c) {
        try { return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName; }
        catch (Exception e) { return "?"; }
    }
    public static int versionCode(Context c) {
        try { return (int) c.getPackageManager().getPackageInfo(c.getPackageName(), 0).getLongVersionCode(); }
        catch (Exception e) { return 0; }
    }

    public static String buildDiagnosticText(Context c) {
        StringBuilder sb = new StringBuilder();
        sb.append("Musely 诊断包\n生成时间: ")
            .append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()))
            .append("\n版本: ").append(versionName(c)).append(" (").append(versionCode(c)).append(")")
            .append("\n包名: ").append(c.getPackageName())
            .append("\n设备: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL)
            .append(" (").append(Build.DEVICE).append(")")
            .append("\nAndroid: ").append(Build.VERSION.RELEASE)
            .append(" (API ").append(Build.VERSION.SDK_INT).append(")")
            .append("\nABI: ").append(String.join(",", Build.SUPPORTED_ABIS))
            .append("\nMPV 可用: ").append(Build.VERSION.SDK_INT >= 26 ? "是" : "否（需 Android 8.0+）")
            .append("\n默认内核: ").append(Settings.playerKernel(c) == 1 ? "MPV" : "EXO")
            .append(" / EXO失败自动切MPV: ").append(Settings.exoFallbackMpv(c) ? "开" : "关")
            .append(" / 解码模式: ")
            .append(new String[]{"自动", "仅硬解", "仅软解"}[Math.max(0, Math.min(2, Settings.decodeMode(c)))])
            .append("\n服务器类型: ").append(Api.serverType)
            .append("（地址/账号已脱敏，不在诊断包内）\n");
        // 解码器能力摘要
        try {
            List<String> decoders = new ArrayList<>();
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (info.isEncoder()) continue;
                for (String mime : info.getSupportedTypes())
                    if (mime.startsWith("video/")) decoders.add(info.getName() + " " + mime);
            }
            sb.append("\n视频解码器:\n");
            for (String d : decoders) sb.append("  ").append(d).append("\n");
        } catch (Exception ignored) {}
        // 设置（脱敏）
        sb.append("\n设置（已脱敏）:\n");
        SharedPreferences prefs = c.getSharedPreferences("musely", 0);
        for (Map.Entry<String, ?> e : new TreeMap<>(prefs.getAll()).entrySet()) {
            if (isSensitiveKey(e.getKey())) continue;
            sb.append("  ").append(e.getKey()).append("=").append(e.getValue()).append("\n");
        }
        // 崩溃日志尾部
        sb.append("\n崩溃日志（最后部分）:\n");
        try {
            File dir = c.getExternalFilesDir(null);
            File f = dir == null ? null : new File(dir, "crash.log");
            if (f != null && f.exists()) {
                String txt = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
                if (txt.length() > 30000) txt = txt.substring(txt.length() - 30000);
                sb.append(scrub(txt));
            } else sb.append("（无）\n");
        } catch (Exception e) {
            sb.append("读取失败: ").append(e.getMessage()).append("\n");
        }
        sb.append("\n最近播放失败详情:\n")
            .append(lastPlaybackDetail.isEmpty() ? "（无）\n" : scrub(lastPlaybackDetail) + "\n");
        sb.append("\n说明: 本文件由用户手动导出，不含账号密码/token/API Key/PIN/服务器地址。\n");
        return sb.toString();
    }

    public static File exportText(Context c, String prefix, String text) throws Exception {
        File dir = c.getExternalFilesDir(null);
        if (dir == null) dir = c.getFilesDir();
        String name = prefix + "-"
            + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".txt";
        File f = new File(dir, name);
        Files.write(f.toPath(), text.getBytes(StandardCharsets.UTF_8));
        return f;
    }

    /** 分享文件；电视上没有分享应用时返回 false，调用方提示本地路径。 */
    public static boolean shareFile(Context c, File f, String title) {
        try {
            Uri uri = androidx.core.content.FileProvider.getUriForFile(
                c, "com.emily.musely.fileprovider", f);
            Intent it = new Intent(Intent.ACTION_SEND);
            it.setType("text/plain");
            it.putExtra(Intent.EXTRA_STREAM, uri);
            it.putExtra(Intent.EXTRA_SUBJECT, title);
            it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            c.startActivity(Intent.createChooser(it, title));
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
