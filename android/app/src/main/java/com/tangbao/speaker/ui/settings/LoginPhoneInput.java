package com.tangbao.speaker.ui.settings;

/** 手机号输入解析：返回 [区号, 本地号码]。 */
final class LoginPhoneInput {

    private LoginPhoneInput() {
    }

    /** 支持 +86 138...、+86138...、+区号 手机号 和纯手机号；去除空格与连字符。 */
    static String[] parse(String raw) {
        String s = raw == null ? "" : raw.trim();
        String area = "+86";
        String mobile;
        if (s.startsWith("+")) {
            int sp = s.indexOf(' ');
            if (sp > 0) {
                area = s.substring(0, sp).trim();
                mobile = s.substring(sp + 1).trim();
            } else if (s.startsWith("+86")) {
                mobile = s.substring(3).trim();
            } else {
                mobile = s;
            }
        } else {
            mobile = s;
        }
        mobile = mobile.replaceAll("[\\s-]", "");
        return new String[]{area, mobile};
    }
}
