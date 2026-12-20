# 第三方署名与许可证

## KSPlayer（音画同步模型移植来源）
- 项目：KSPlayer，作者 kingslay
- 地址：https://github.com/kingslay/KSPlayer
- 许可证：GNU General Public License v3.0（GPL-3.0），全文见 `LICENSE`
- 说明：Musely 1.9.4 的音画同步模型（音频主时钟、信源时间戳、输出延迟
  补偿、小缓冲）移植自 KSPlayer（Lenna 所用播放内核）的同步逻辑，
  以 Java 在 Android EXO/MPV 之上重新实现（见 `AudioLatency.java`、
  `AudioSyncSink.java` 文件头署名）。

## GPL-3.0 义务（分发 Musely 时）
- 保留本署名与 `LICENSE` 许可证全文；
- 分发 APK 时同时提供对应完整源码（源码包随 APK 一同交付）；
- 衍生作品继续以 GPL-3.0 授权，不得闭源分发。

## 其他组件
- AndroidX Media3：Apache-2.0
- libmpv / FFmpeg：LGPL/GPL（见各自项目）
