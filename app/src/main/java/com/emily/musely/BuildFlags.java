package com.emily.musely;

/**
 * 构建形态开关。源码内默认值是 release 安全形态：无预置弹幕地址、
 * 无预置 AI 源。personal 形态由 manual/build-manual.sh 在构建时生成
 * 同名类覆盖（默认值来自不进源码包的 manual/personal-defaults.properties），
 * 她个人版的弹幕/AI 预置不受影响；正式分发包不带任何个人 token/Key。
 */
public final class BuildFlags {
    private BuildFlags() {}
    public static final boolean PERSONAL = false;
    public static final String DANMAKU_DEFAULT_API = "";
    public static final String AI_DEFAULT_URL = "";
    public static final String AI_DEFAULT_MODEL = "";
    public static final String AI_DEFAULT_KEY = "";
}
