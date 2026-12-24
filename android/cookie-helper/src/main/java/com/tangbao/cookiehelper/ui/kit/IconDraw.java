package com.tangbao.cookiehelper.ui.kit;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;

/**
 * 纯 Canvas 线性图标（24×24 网格），不依赖 vector drawable，4.4 全兼容。
 * 用法：{@code IconDraw.draw(canvas, IconDraw.MIC, cx, cy, size, color, strokeDp)}。
 */
public final class IconDraw {

    public static final int MIC = 1, MIC_OFF = 2, GEAR = 3, CLOCK = 4, ALARM = 5, PHOTO = 6,
            CLOUD = 7, WIFI = 8, KEY = 9, INFO = 10, CHEVRON_R = 11, CHEVRON_L = 12, CHECK = 13,
            PLUS = 14, CLOSE = 15, STOP = 16, SUN = 17, MOON = 18, SPEAKER = 19, LIST = 20,
            VOLUME = 21, WAVE = 22, INTERRUPT = 23, TEXT = 24, FOLDER = 25, BOLT = 26,
            WEATHER_SUN = 27, WEATHER_CLOUD = 28, WEATHER_RAIN = 29, WEATHER_SNOW = 30,
            WEATHER_THUNDER = 31, WEATHER_FOG = 32, THERMOMETER = 33, HUMIDITY = 34, BACK = 35,
            DOTS = 36, HEART = 37, TRASH = 38, BELL = 39, MUSIC = 40,
            PLAY = 41, PAUSE = 42, PREV_TRACK = 43, NEXT_TRACK = 44, SEEK_BACK = 45, SEEK_FWD = 46,
            REPEAT_ALL = 47, REPEAT_ONE = 48, SHUFFLE = 49;

    private IconDraw() {
    }

    public static void draw(Canvas c, int icon, float cx, float cy, float sizePx, int color, float strokeDp) {
        float s = sizePx / 24f;
        if (s <= 0.01f) {
            return;
        }
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        p.setStyle(Paint.Style.STROKE);
        // Canvas 随后按 s 缩放 24x24 坐标系：线宽必须除以 s，高密度屏才不会加粗成黑块
        p.setStrokeWidth(Theme.dp(strokeDp) / s);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        c.save();
        c.translate(cx - sizePx / 2f, cy - sizePx / 2f);
        c.scale(s, s);
        drawPath(c, p, icon);
        c.restore();
    }

    public static void draw(Canvas c, int icon, float cx, float cy, float sizePx, int color) {
        draw(c, icon, cx, cy, sizePx, color, 1.45f);
    }

    private static void drawPath(Canvas c, Paint p, int icon) {
        Path path = new Path();
        switch (icon) {
            case MIC:
                roundRect(c, p, 9, 3, 15, 13, 3);
                path.reset();
                path.moveTo(5, 11);
                path.quadTo(5, 17, 12, 17);
                path.quadTo(19, 17, 19, 11);
                c.drawPath(path, p);
                line(c, p, 12, 17, 12, 21);
                line(c, p, 8.5f, 21, 15.5f, 21);
                break;
            case MIC_OFF:
                roundRect(c, p, 9, 3, 15, 13, 3);
                path.reset();
                path.moveTo(5, 11);
                path.quadTo(5, 17, 12, 17);
                path.quadTo(19, 17, 19, 11);
                c.drawPath(path, p);
                line(c, p, 12, 17, 12, 21);
                line(c, p, 4, 4, 20, 20);
                break;
            case GEAR:
                circle(c, p, 12, 12, 3.0f);
                circle(c, p, 12, 12, 6.8f);
                for (int i = 0; i < 8; i++) {
                    double a = Math.PI / 4 * i;
                    line(c, p, 12 + (float) Math.cos(a) * 6.8f, 12 + (float) Math.sin(a) * 6.8f,
                            12 + (float) Math.cos(a) * 9.2f, 12 + (float) Math.sin(a) * 9.2f);
                }
                break;
            case CLOCK:
                circle(c, p, 12, 12, 8.6f);
                line(c, p, 12, 7.5f, 12, 12.4f);
                line(c, p, 12, 12.4f, 15.4f, 14.2f);
                break;
            case ALARM:
                circle(c, p, 12, 13, 7.4f);
                line(c, p, 12, 9.4f, 12, 13.2f);
                line(c, p, 12, 13.2f, 14.6f, 14.8f);
                path.reset();
                path.moveTo(4.2f, 5.2f);
                path.lineTo(7.4f, 2.6f);
                c.drawPath(path, p);
                path.reset();
                path.moveTo(19.8f, 5.2f);
                path.lineTo(16.6f, 2.6f);
                c.drawPath(path, p);
                line(c, p, 6.6f, 21.4f, 9.2f, 19.4f);
                line(c, p, 17.4f, 21.4f, 14.8f, 19.4f);
                break;
            case PHOTO:
                roundRect(c, p, 3, 4.6f, 21, 19.4f, 3);
                circle(c, p, 8.6f, 9.6f, 1.7f);
                path.reset();
                path.moveTo(4.4f, 17.6f);
                path.lineTo(9.8f, 12.4f);
                path.lineTo(13.4f, 15.8f);
                path.lineTo(16.6f, 12.8f);
                path.lineTo(20, 16.2f);
                c.drawPath(path, p);
                break;
            case CLOUD:
                path.reset();
                path.moveTo(7.4f, 18);
                path.quadTo(3.4f, 18, 3.4f, 14.6f);
                path.quadTo(3.4f, 11.4f, 6.8f, 11.2f);
                path.quadTo(7.6f, 6.8f, 12.2f, 6.8f);
                path.quadTo(16.6f, 6.8f, 17.4f, 11);
                path.quadTo(20.8f, 11.4f, 20.8f, 14.6f);
                path.quadTo(20.8f, 18, 16.8f, 18);
                path.close();
                c.drawPath(path, p);
                break;
            case WIFI:
                path.reset();
                path.moveTo(3.4f, 9.4f);
                path.quadTo(12, 2.6f, 20.6f, 9.4f);
                c.drawPath(path, p);
                path.reset();
                path.moveTo(6.6f, 13);
                path.quadTo(12, 8.6f, 17.4f, 13);
                c.drawPath(path, p);
                path.reset();
                path.moveTo(9.8f, 16.6f);
                path.quadTo(12, 14.8f, 14.2f, 16.6f);
                c.drawPath(path, p);
                filled(c, p, 12, 19.6f, 1.5f);
                break;
            case KEY:
                circle(c, p, 8, 8, 4.2f);
                line(c, p, 11, 11, 19.6f, 19.6f);
                line(c, p, 16.4f, 16.4f, 18.4f, 14.4f);
                line(c, p, 18.8f, 18.8f, 20.6f, 17);
                break;
            case INFO:
                circle(c, p, 12, 12, 8.6f);
                filled(c, p, 12, 8, 1.15f);
                line(c, p, 12, 11.4f, 12, 16.2f);
                break;
            case CHEVRON_R:
            case BACK:
                path.reset();
                path.moveTo(9.6f, 5.6f);
                path.lineTo(16, 12);
                path.lineTo(9.6f, 18.4f);
                c.drawPath(path, p);
                break;
            case CHEVRON_L:
                path.reset();
                path.moveTo(14.4f, 5.6f);
                path.lineTo(8, 12);
                path.lineTo(14.4f, 18.4f);
                c.drawPath(path, p);
                break;
            case CHECK:
                path.reset();
                path.moveTo(4.6f, 12.6f);
                path.lineTo(9.6f, 17.6f);
                path.lineTo(19.6f, 6.4f);
                c.drawPath(path, p);
                break;
            case PLUS:
                line(c, p, 12, 5, 12, 19);
                line(c, p, 5, 12, 19, 12);
                break;
            case CLOSE:
                line(c, p, 6, 6, 18, 18);
                line(c, p, 18, 6, 6, 18);
                break;
            case STOP:
                roundRect(c, p, 7, 7, 17, 17, 2.4f);
                break;
            case SUN:
                circle(c, p, 12, 12, 4.2f);
                for (int i = 0; i < 8; i++) {
                    double a = Math.PI / 4 * i;
                    line(c, p, 12 + (float) Math.cos(a) * 6.6f, 12 + (float) Math.sin(a) * 6.6f,
                            12 + (float) Math.cos(a) * 9.2f, 12 + (float) Math.sin(a) * 9.2f);
                }
                break;
            case MOON:
                path.reset();
                path.moveTo(19.5f, 14.5f);
                path.arcTo(new RectF(4.0f, 3.5f, 20.0f, 19.5f), 25f, 220f, false);
                path.cubicTo(10.5f, 7.0f, 13.0f, 14.2f, 19.5f, 14.5f);
                path.close();
                c.drawPath(path, p);
                break;
            case SPEAKER:
                path.reset();
                path.moveTo(4.6f, 9.4f);
                path.lineTo(8.6f, 9.4f);
                path.lineTo(13, 5.2f);
                path.lineTo(13, 18.8f);
                path.lineTo(8.6f, 14.6f);
                path.lineTo(4.6f, 14.6f);
                path.close();
                c.drawPath(path, p);
                path.reset();
                path.moveTo(16, 9.4f);
                path.quadTo(18.4f, 12, 16, 14.6f);
                c.drawPath(path, p);
                break;
            case LIST:
                line(c, p, 4, 7, 20, 7);
                line(c, p, 4, 12, 20, 12);
                line(c, p, 4, 17, 20, 17);
                break;
            case VOLUME:
                path.reset();
                path.moveTo(4.6f, 9.4f);
                path.lineTo(8.6f, 9.4f);
                path.lineTo(13, 5.2f);
                path.lineTo(13, 18.8f);
                path.lineTo(8.6f, 14.6f);
                path.lineTo(4.6f, 14.6f);
                path.close();
                c.drawPath(path, p);
                path.reset();
                path.moveTo(16, 8.4f);
                path.quadTo(19.4f, 12, 16, 15.6f);
                c.drawPath(path, p);
                path.reset();
                path.moveTo(18, 5.6f);
                path.quadTo(23, 12, 18, 18.4f);
                c.drawPath(path, p);
                break;
            case WAVE: {
                float[] xs = {4.5f, 8.2f, 12f, 15.8f, 19.5f};
                float[] hs = {3.0f, 6.2f, 8.8f, 6.2f, 3.0f};
                for (int i = 0; i < 5; i++) {
                    line(c, p, xs[i], 12f - hs[i], xs[i], 12f + hs[i]);
                }
                break;
            }
            case INTERRUPT:
                path.reset();
                path.moveTo(12, 3.4f);
                path.lineTo(20.4f, 20.6f);
                path.lineTo(3.6f, 20.6f);
                path.close();
                c.drawPath(path, p);
                line(c, p, 12, 9.4f, 12, 14.4f);
                filled(c, p, 12, 17.2f, 1.1f);
                break;
            case TEXT:
                line(c, p, 4, 6.4f, 20, 6.4f);
                line(c, p, 12, 6.4f, 12, 19);
                line(c, p, 8.4f, 19, 15.6f, 19);
                break;
            case FOLDER:
                path.reset();
                path.moveTo(3.4f, 7.4f);
                path.lineTo(10, 7.4f);
                path.lineTo(11.8f, 9.6f);
                path.lineTo(20.6f, 9.6f);
                path.lineTo(20.6f, 18.4f);
                path.lineTo(3.4f, 18.4f);
                path.close();
                c.drawPath(path, p);
                break;
            case BOLT:
                path.reset();
                path.moveTo(13.4f, 3.4f);
                path.lineTo(7, 13.4f);
                path.lineTo(11.6f, 13.4f);
                path.lineTo(10.2f, 20.6f);
                path.lineTo(17, 10.2f);
                path.lineTo(12.2f, 10.2f);
                path.close();
                c.drawPath(path, p);
                break;
            case WEATHER_SUN:
                circle(c, p, 12, 12, 4.6f);
                for (int i = 0; i < 8; i++) {
                    double a = Math.PI / 4 * i;
                    line(c, p, 12 + (float) Math.cos(a) * 6.8f, 12 + (float) Math.sin(a) * 6.8f,
                            12 + (float) Math.cos(a) * 9.4f, 12 + (float) Math.sin(a) * 9.4f);
                }
                break;
            case WEATHER_CLOUD:
                drawPath(c, p, CLOUD);
                break;
            case WEATHER_RAIN:
                path.reset();
                path.moveTo(6.4f, 13.4f);
                path.quadTo(3, 13.4f, 3, 10.6f);
                path.quadTo(3, 7.8f, 6, 7.6f);
                path.quadTo(6.8f, 3.8f, 11.4f, 3.8f);
                path.quadTo(15.6f, 3.8f, 16.4f, 7.4f);
                path.quadTo(19.6f, 7.8f, 19.6f, 10.6f);
                path.quadTo(19.6f, 13.4f, 16, 13.4f);
                c.drawPath(path, p);
                line(c, p, 8, 16.4f, 7, 20);
                line(c, p, 12.4f, 16.4f, 11.4f, 20);
                line(c, p, 16.8f, 16.4f, 15.8f, 20);
                break;
            case WEATHER_SNOW:
                for (int i = 0; i < 3; i++) {
                    float x = 7.4f + i * 4.6f;
                    line(c, p, x - 1.8f, 16.4f, x + 1.8f, 20);
                    line(c, p, x + 1.8f, 16.4f, x - 1.8f, 20);
                }
                drawPath(c, p, CLOUD);
                break;
            case WEATHER_THUNDER:
                drawPath(c, p, CLOUD);
                path.reset();
                path.moveTo(13, 12.4f);
                path.lineTo(9.6f, 17.4f);
                path.lineTo(12.4f, 17.4f);
                path.lineTo(11.4f, 21.6f);
                path.lineTo(15.6f, 16);
                path.lineTo(12.8f, 16);
                path.close();
                c.drawPath(path, p);
                break;
            case WEATHER_FOG:
                line(c, p, 4.6f, 9, 19.4f, 9);
                line(c, p, 3, 13, 17.8f, 13);
                line(c, p, 6.4f, 17, 21, 17);
                break;
            case THERMOMETER:
                roundRect(c, p, 9.6f, 3, 14.4f, 15, 2.4f);
                circle(c, p, 12, 17.4f, 3.2f);
                line(c, p, 12, 17.4f, 12, 10.4f);
                break;
            case HUMIDITY:
                path.reset();
                path.moveTo(12, 3.4f);
                path.quadTo(19.4f, 12.4f, 12, 20.4f);
                path.quadTo(4.6f, 12.4f, 12, 3.4f);
                path.close();
                c.drawPath(path, p);
                break;
            case DOTS:
                filled(c, p, 6, 12, 1.4f);
                filled(c, p, 12, 12, 1.4f);
                filled(c, p, 18, 12, 1.4f);
                break;
            case HEART:
                path.reset();
                path.moveTo(12, 20.4f);
                path.quadTo(3, 14.4f, 3, 9.4f);
                path.quadTo(3, 4.4f, 8, 4.4f);
                path.quadTo(12, 4.4f, 12, 8.4f);
                path.quadTo(12, 4.4f, 16, 4.4f);
                path.quadTo(21, 4.4f, 21, 9.4f);
                path.quadTo(21, 14.4f, 12, 20.4f);
                c.drawPath(path, p);
                break;
            case TRASH:
                line(c, p, 4, 6.6f, 20, 6.6f);
                roundRect(c, p, 6.4f, 6.6f, 17.6f, 20.4f, 2);
                line(c, p, 9.6f, 6.6f, 9.6f, 4);
                line(c, p, 14.4f, 6.6f, 14.4f, 4);
                line(c, p, 9.6f, 4, 14.4f, 4);
                break;
            case BELL:
                path.reset();
                path.moveTo(5.4f, 17.4f);
                path.lineTo(6.6f, 15.6f);
                path.lineTo(6.6f, 10.4f);
                path.quadTo(6.6f, 4.6f, 12, 4.6f);
                path.quadTo(17.4f, 4.6f, 17.4f, 10.4f);
                path.lineTo(17.4f, 15.6f);
                path.lineTo(18.6f, 17.4f);
                path.close();
                c.drawPath(path, p);
                path.reset();
                path.moveTo(9.6f, 17.4f);
                path.quadTo(12, 21.4f, 14.4f, 17.4f);
                c.drawPath(path, p);
                break;
            case MUSIC:
                circle(c, p, 7.5f, 17.2f, 2.3f);
                circle(c, p, 17.0f, 15.6f, 2.3f);
                path.reset();
                path.moveTo(9.8f, 17.2f);
                path.lineTo(9.8f, 6.2f);
                path.lineTo(19.3f, 4.6f);
                path.lineTo(19.3f, 15.6f);
                c.drawPath(path, p);
                break;
            case PLAY: {
                Paint.Style old = p.getStyle();
                p.setStyle(Paint.Style.FILL_AND_STROKE);
                path.reset();
                path.moveTo(7.5f, 5.4f);
                path.lineTo(18.6f, 12f);
                path.lineTo(7.5f, 18.6f);
                path.close();
                c.drawPath(path, p);
                p.setStyle(old);
                break;
            }
            case PAUSE: {
                Paint.Style old = p.getStyle();
                p.setStyle(Paint.Style.FILL);
                c.drawRoundRect(new RectF(6.8f, 5.2f, 10.2f, 18.8f), 1.3f, 1.3f, p);
                c.drawRoundRect(new RectF(13.8f, 5.2f, 17.2f, 18.8f), 1.3f, 1.3f, p);
                p.setStyle(old);
                break;
            }
            case PREV_TRACK: {
                line(c, p, 5.8f, 5.8f, 5.8f, 18.2f);
                Paint.Style old = p.getStyle();
                p.setStyle(Paint.Style.FILL_AND_STROKE);
                path.reset();
                path.moveTo(18.2f, 6.0f);
                path.lineTo(8.8f, 12f);
                path.lineTo(18.2f, 18.0f);
                path.close();
                c.drawPath(path, p);
                p.setStyle(old);
                break;
            }
            case NEXT_TRACK: {
                Paint.Style old = p.getStyle();
                p.setStyle(Paint.Style.FILL_AND_STROKE);
                path.reset();
                path.moveTo(5.8f, 6.0f);
                path.lineTo(15.2f, 12f);
                path.lineTo(5.8f, 18.0f);
                path.close();
                c.drawPath(path, p);
                p.setStyle(old);
                line(c, p, 18.2f, 5.8f, 18.2f, 18.2f);
                break;
            }
            case SEEK_BACK: {
                // 逆时针圆形箭头（gobackward.15 苹果风格）
                RectF arc = new RectF(4.4f, 4.8f, 19.6f, 20.0f);
                c.drawArc(arc, -110f, -295f, false, p);
                path.reset();
                path.moveTo(9.4f, 2.9f);
                path.lineTo(6.4f, 5.6f);
                path.lineTo(10.0f, 7.6f);
                c.drawPath(path, p);
                drawCenterNum(c, p, "15");
                break;
            }
            case SEEK_FWD: {
                // 顺时针圆形箭头（goforward.15 苹果风格）
                RectF arc = new RectF(4.4f, 4.8f, 19.6f, 20.0f);
                c.drawArc(arc, -70f, 295f, false, p);
                path.reset();
                path.moveTo(14.6f, 2.9f);
                path.lineTo(17.6f, 5.6f);
                path.lineTo(14.0f, 7.6f);
                c.drawPath(path, p);
                drawCenterNum(c, p, "15");
                break;
            }
            case REPEAT_ALL:
                drawRepeatTrack(c, p, path);
                break;
            case REPEAT_ONE:
                drawRepeatTrack(c, p, path);
                drawCenterNum(c, p, "1");
                break;
            case SHUFFLE: {
                // 交叉双箭头（shuffle 苹果风格）
                path.reset();
                path.moveTo(3.8f, 7.2f);
                path.lineTo(8.2f, 7.2f);
                path.lineTo(15.6f, 16.8f);
                path.lineTo(20.0f, 16.8f);
                c.drawPath(path, p);

                path.reset();
                path.moveTo(15.6f, 7.2f);
                path.lineTo(20.0f, 7.2f);
                c.drawPath(path, p);
                path.reset();
                path.moveTo(3.8f, 16.8f);
                path.lineTo(8.2f, 16.8f);
                path.lineTo(10.5f, 13.8f);
                c.drawPath(path, p);
                path.reset();
                path.moveTo(13.5f, 9.9f);
                path.lineTo(15.6f, 7.2f);
                c.drawPath(path, p);

                // 右上与右下箭头尖
                path.reset();
                path.moveTo(17.6f, 4.9f);
                path.lineTo(20.2f, 7.2f);
                path.lineTo(17.6f, 9.5f);
                c.drawPath(path, p);

                path.reset();
                path.moveTo(17.6f, 14.5f);
                path.lineTo(20.2f, 16.8f);
                path.lineTo(17.6f, 19.1f);
                c.drawPath(path, p);
                break;
            }
            default:
                circle(c, p, 12, 12, 8.6f);
                break;
        }
    }

    private static void line(Canvas c, Paint p, float x1, float y1, float x2, float y2) {
        c.drawLine(x1, y1, x2, y2, p);
    }

    private static void circle(Canvas c, Paint p, float x, float y, float r) {
        p.setStyle(Paint.Style.STROKE);
        c.drawCircle(x, y, r, p);
    }

    private static void filled(Canvas c, Paint p, float x, float y, float r) {
        Paint.Style old = p.getStyle();
        p.setStyle(Paint.Style.FILL);
        c.drawCircle(x, y, r, p);
        p.setStyle(old);
    }

    private static void roundRect(Canvas c, Paint p, float l, float t, float r, float b, float rad) {
        p.setStyle(Paint.Style.STROKE);
        c.drawRoundRect(new RectF(l, t, r, b), rad, rad, p);
    }

    private static void drawRepeatTrack(Canvas c, Paint p, Path path) {
        path.reset();
        path.moveTo(17.2f, 4.6f);
        path.lineTo(19.6f, 6.8f);
        path.lineTo(17.2f, 9.0f);
        c.drawPath(path, p);

        path.reset();
        path.moveTo(4.4f, 11.4f);
        path.lineTo(4.4f, 9.2f);
        path.quadTo(4.4f, 6.8f, 6.8f, 6.8f);
        path.lineTo(19.4f, 6.8f);
        c.drawPath(path, p);

        path.reset();
        path.moveTo(6.8f, 19.4f);
        path.lineTo(4.4f, 17.2f);
        path.lineTo(6.8f, 15.0f);
        c.drawPath(path, p);

        path.reset();
        path.moveTo(19.6f, 12.6f);
        path.lineTo(19.6f, 14.8f);
        path.quadTo(19.6f, 17.2f, 17.2f, 17.2f);
        path.lineTo(4.6f, 17.2f);
        c.drawPath(path, p);
    }

    private static void drawCenterNum(Canvas c, Paint srcPaint, String num) {
        Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
        tp.setColor(srcPaint.getColor());
        tp.setStyle(Paint.Style.FILL);
        tp.setTextAlign(Paint.Align.CENTER);
        tp.setTextSize(7.2f);
        tp.setFakeBoldText(true);
        c.drawText(num, 12.0f, 15.1f, tp);
    }
}
