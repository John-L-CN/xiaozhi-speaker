package com.xiaozhi.speaker.data;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/** {@link PhotoStore#classify(String, String)} 媒体类型识别与未知文件自动跳过单测。 */
public class PhotoStoreClassifyTest {

    @Test
    public void classifiesImagesVideosHtmlAndSkipsUnsupported() {
        assertEquals(PhotoStore.KIND_IMAGE, PhotoStore.classify("family.JPG", null));
        assertEquals(PhotoStore.KIND_IMAGE, PhotoStore.classify("/sdcard/DCIM/p.webp", "image/webp"));
        assertEquals(PhotoStore.KIND_VIDEO, PhotoStore.classify("holiday.mp4?token=1", null));
        assertEquals(PhotoStore.KIND_VIDEO, PhotoStore.classify("doc_123", "video/mp4"));
        assertEquals(PhotoStore.KIND_HTML, PhotoStore.classify("starry.HTML", null));
        assertEquals(PhotoStore.KIND_HTML, PhotoStore.classify("doc_456", "text/html"));

        // 不支持的文件必须返回 0，以便在混合目录自动跳过
        assertEquals(0, PhotoStore.classify("readme.txt", "text/plain"));
        assertEquals(0, PhotoStore.classify("manual.pdf", "application/pdf"));
        assertEquals(0, PhotoStore.classify("vector.svg", "image/svg+xml"));
        assertEquals(0, PhotoStore.classify("archive.zip", "application/zip"));
        assertEquals(0, PhotoStore.classify(null, null));
    }
}
