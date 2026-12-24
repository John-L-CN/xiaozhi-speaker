package com.tangbao.cookiehelper;

/** 扫描到的一台糖包音箱。 */
public final class LanSpeaker {

    public final String host;
    public final int port;
    public final String model;
    public final boolean authRequired;
    public volatile boolean selected = true;
    public volatile String status = "";

    public LanSpeaker(String host, int port, String model, boolean authRequired) {
        this.host = host;
        this.port = port;
        this.model = model == null ? "" : model;
        this.authRequired = authRequired;
    }

    public String key() {
        return host + ":" + port;
    }

    public String title() {
        String base = model.isEmpty() ? "糖包音箱" : model;
        return base + " · " + host + ":" + port;
    }

    public String authLabel() {
        return authRequired ? "设了后台密码" : "免密";
    }
}
