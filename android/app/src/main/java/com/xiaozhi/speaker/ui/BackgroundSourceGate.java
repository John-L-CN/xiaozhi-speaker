package com.xiaozhi.speaker.ui;

/**
 * 背景来源重载闸门：区分「配置已经变了」与「新来源已经真正开始加载」。
 *
 * <p>HomeActivity 退到设置页时仍会收到配置广播，但此时壁纸并未展示；
 * 若在那一刻就把来源标记为已加载，回到主页后会误判来源未变，继续显示旧壁纸直到重启。
 * 因此配置变化只更新 current，真正调用加载时才 markLoaded。
 */
final class BackgroundSourceGate {

    private String loadedSig = "";
    private String currentSig = "";

    /** 记录最新配置签名；返回值表示相对「已加载来源」是否有变化。 */
    boolean update(String sig) {
        currentSig = sig == null ? "" : sig;
        return !currentSig.equals(loadedSig);
    }

    /** 当前配置与已加载来源不一致。 */
    boolean needsReload() {
        return !currentSig.equals(loadedSig);
    }

    /** 标记当前配置已经开始加载（真正调用 loadPlaylistAsync 时调用）。 */
    void markLoaded() {
        loadedSig = currentSig;
    }
}
