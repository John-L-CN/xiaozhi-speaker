package com.tangbao.speaker.service;

import android.Manifest;
import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Base64;
import android.view.Surface;
import android.view.WindowManager;

import com.tangbao.speaker.util.Logs;
import com.tangbao.speaker.util.Perms;

import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 糖包音箱“AI 拍照”的 Android 相机实现：拍一张 JPEG 后以 base64 交回 Rust，
 * 由 Rust 负责上传到网关下发的视觉服务并解析文字描述。
 *
 * <p>使用平台自带 {@code android.hardware.Camera}（API 19 起可用，纯 framework，
 * 不引入 CameraX/Camera2 依赖）。相机必须在带 Looper 的线程上创建与回调，
 * 因此每次拍照临时起一条 {@code xz-camera} HandlerThread，拍完即退出。
 *
 * <p>返回给 JNI 的 JSON：
 * <ul>
 *   <li>成功：{@code {"ok":true,"jpeg":"<base64 NO_WRAP>"}}</li>
 *   <li>失败：{@code {"ok":false,"error":"中文原因"}}</li>
 * </ul>
 */
public final class SpeakerCamera {

    private static final String TAG = "XZXzCamera";
    private static final long CAPTURE_TIMEOUT_MS = 12_000L;
    /** 同一时刻只允许一张拍照，避免相机被并发 open 抢占。 */
    private static final Object LOCK = new Object();
    /** 图片上传目标尺寸（仅用于挑选最接近的 JPEG 档位）。 */
    private static final int TARGET_W = 1280;
    private static final int TARGET_H = 960;

    private SpeakerCamera() {
    }

    /** 拍照入口。可在任意线程调用，内部会阻塞等待结果。 */
    public static String capture(Context ctx, int requestedIndex) {
        if (ctx == null) {
            return err("应用尚未初始化");
        }
        final Context app = ctx.getApplicationContext();
        if (!Perms.hasCamera(app)) {
            return err("没有相机权限，请在系统设置中允许本应用使用相机");
        }

        synchronized (LOCK) {
            final int cameraCount;
            try {
                cameraCount = Camera.getNumberOfCameras();
            } catch (Throwable t) {
                Logs.w(TAG, "getNumberOfCameras failed", t);
                return err("读取摄像头列表失败");
            }
            if (cameraCount <= 0) {
                return err("这台设备没有可用摄像头");
            }
            if (requestedIndex < 0) {
                return err("摄像头编号无效");
            }
            // 编号越界时退到最后一个可用编号，避免模型报出不存在的高编号直接失败。
            final int index = requestedIndex >= cameraCount ? cameraCount - 1 : requestedIndex;

            final HandlerThread thread = new HandlerThread("xz-camera");
            thread.start();
            final Handler handler = new Handler(thread.getLooper());
            final CountDownLatch done = new CountDownLatch(1);
            final AtomicReference<String> result = new AtomicReference<>();
            final AtomicReference<Camera> holder = new AtomicReference<>();
            final AtomicBoolean released = new AtomicBoolean(false);

            try {
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        Camera camera = null;
                        try {
                            camera = Camera.open(index);
                            if (camera == null) {
                                result.set(err("打不开摄像头，可能被其他应用占用"));
                                done.countDown();
                                return;
                            }
                            holder.set(camera);
                            prepare(camera, index, app);

                            final Camera target = camera;
                            camera.takePicture(null, null, new Camera.PictureCallback() {
                                @Override
                                public void onPictureTaken(byte[] data, Camera cbCamera) {
                                    try {
                                        if (data == null || data.length == 0) {
                                            result.set(err("相机没有拍到画面"));
                                        } else if (data.length > 8 * 1024 * 1024) {
                                            result.set(err("照片过大，无法上传"));
                                        } else {
                                            result.set(ok(data));
                                        }
                                    } catch (Throwable t) {
                                        Logs.w(TAG, "encode jpeg failed", t);
                                        result.set(err("照片编码失败"));
                                    } finally {
                                        closeQuietly(target, released);
                                        done.countDown();
                                    }
                                }
                            });
                        } catch (Throwable t) {
                            Logs.w(TAG, "camera open/capture failed index=" + index, t);
                            closeQuietly(camera, released);
                            result.set(err(captureError(t)));
                            done.countDown();
                        }
                    }
                });

                boolean finished;
                try {
                    finished = done.await(CAPTURE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    finished = false;
                }
                if (!finished) {
                    // 超时：把释放动作投回相机线程执行（Camera 需在创建它的线程释放）。
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            closeQuietly(holder.get(), released);
                        }
                    });
                    result.set(err("拍照超时，请稍后重试"));
                }
                String json = result.get();
                return json != null ? json : err("拍照没有返回结果");
            } finally {
                thread.quitSafely();
            }
        }
    }

    /** 在相机线程上配置参数、挂一个不显示的预览纹理并开始预览。 */
    private static void prepare(Camera camera, int index, Context app) throws Exception {
        Camera.CameraInfo info = new Camera.CameraInfo();
        Camera.getCameraInfo(index, info);
        Camera.Parameters p = camera.getParameters();

        choosePictureSize(p);
        choosePreviewSize(p);
        p.setPictureFormat(ImageFormat.JPEG);
        p.setJpegQuality(85);

        int deviceRotation = displayRotation(app);
        int degrees;
        if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
            degrees = (info.orientation + deviceRotation) % 360;
        } else {
            degrees = (info.orientation - deviceRotation + 360) % 360;
        }
        p.setRotation(degrees);
        try {
            if (p.getSupportedFocusModes() != null
                    && p.getSupportedFocusModes().contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            }
        } catch (Throwable ignored) {
            // 部分厂商 ROM 声明的对焦模式不可用，保持默认。
        }
        camera.setParameters(p);

        // 某些设备不先挂预览就 takePicture 会直接返回空帧或抛异常；SurfaceTexture 只是占位，不显示画面。
        SurfaceTexture dummy = new SurfaceTexture(0);
        camera.setPreviewTexture(dummy);
        camera.startPreview();
        // 给自动曝光一点收敛时间（约 250ms），避免首帧全黑。
        SystemClock.sleep(250);
    }

    private static void choosePictureSize(Camera.Parameters p) {
        try {
            List<Camera.Size> sizes = p.getSupportedPictureSizes();
            if (sizes == null || sizes.isEmpty()) {
                return;
            }
            Camera.Size best = null;
            long bestScore = Long.MAX_VALUE;
            for (Camera.Size s : sizes) {
                if (s == null || s.width <= 0 || s.height <= 0) {
                    continue;
                }
                long score = Math.abs(s.width - TARGET_W) + Math.abs(s.height - TARGET_H);
                // 同等接近时优先较小的图，减少内存与上传耗时。
                if (score < bestScore || (score == bestScore && best != null
                        && s.width * s.height < best.width * best.height)) {
                    best = s;
                    bestScore = score;
                }
            }
            if (best != null) {
                p.setPictureSize(best.width, best.height);
            }
        } catch (Throwable t) {
            Logs.w(TAG, "choosePictureSize failed", t);
        }
    }

    private static void choosePreviewSize(Camera.Parameters p) {
        try {
            List<Camera.Size> sizes = p.getSupportedPreviewSizes();
            if (sizes == null || sizes.isEmpty()) {
                return;
            }
            Camera.Size best = null;
            long bestScore = Long.MAX_VALUE;
            for (Camera.Size s : sizes) {
                if (s == null || s.width <= 0 || s.height <= 0) {
                    continue;
                }
                long score = Math.abs(s.width - TARGET_W) + Math.abs(s.height - TARGET_H);
                if (score < bestScore) {
                    best = s;
                    bestScore = score;
                }
            }
            if (best != null) {
                p.setPreviewSize(best.width, best.height);
            }
        } catch (Throwable t) {
            Logs.w(TAG, "choosePreviewSize failed", t);
        }
    }

    private static int displayRotation(Context ctx) {
        try {
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            if (wm == null) {
                return 0;
            }
            int rotation = wm.getDefaultDisplay().getRotation();
            if (rotation == Surface.ROTATION_90) {
                return 90;
            }
            if (rotation == Surface.ROTATION_180) {
                return 180;
            }
            if (rotation == Surface.ROTATION_270) {
                return 270;
            }
        } catch (Throwable ignored) {
            // 拿不到窗口信息就按自然方向处理。
        }
        return 0;
    }

    private static void closeQuietly(Camera camera, AtomicBoolean released) {
        if (camera == null || !released.compareAndSet(false, true)) {
            return;
        }
        try {
            camera.stopPreview();
        } catch (Throwable ignored) {
        }
        try {
            camera.release();
        } catch (Throwable t) {
            Logs.w(TAG, "camera release failed", t);
        }
    }

    private static String captureError(Throwable t) {
        String msg = t.getMessage();
        if (msg != null && msg.length() > 0) {
            return "打开相机失败：" + msg;
        }
        return "打开相机失败（" + t.getClass().getSimpleName() + "）";
    }

    private static String ok(byte[] jpeg) {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("jpeg", Base64.encodeToString(jpeg, Base64.NO_WRAP));
            return o.toString();
        } catch (Throwable t) {
            return err("照片编码失败");
        }
    }

    private static String err(String message) {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("error", message == null ? "相机不可用" : message);
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"相机不可用\"}";
        }
    }
}
