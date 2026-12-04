package com.cs.simlab.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 检查完成报文的元数据校验：UID 可信、张数自洽。 */
class ImagingStudyMetadataTest {

    private final ObjectMapper om = new ObjectMapper();

    private ImagingStudyMetadata.Check check(String json) throws Exception {
        return ImagingStudyMetadata.check(om.readTree(json));
    }

    @Test
    void 正常报文按序列求和得出张数() throws Exception {
        var c = check("""
                {"studyUid":"1.2.826.0.1.3680043.10.1.2128386172664164354.20261204115437",
                 "imageCount":49,
                 "series":[{"seriesNumber":1,"sopClass":"CT Image Storage","instanceCount":48},
                           {"seriesNumber":2,"sopClass":"Secondary Capture","instanceCount":1}]}
                """);
        assertTrue(c.acceptable());
        assertTrue(c.countConsistent());
        assertEquals(49, c.imageCount());
        assertEquals("", c.reason());
    }

    @Test
    void imageCount与序列求和不一致时以求和为准() throws Exception {
        var c = check("""
                {"studyUid":"1.2.840.10008.5.1.4.1.1.2.20261204120000",
                 "imageCount":999,
                 "series":[{"seriesNumber":1,"sopClass":"DX Image Storage","instanceCount":2}]}
                """);
        assertTrue(c.acceptable());
        assertFalse(c.countConsistent());
        assertEquals(2, c.imageCount());
        assertTrue(c.reason().contains("999"));
    }

    @Test
    void 序列缺失不允许回填() throws Exception {
        var c = check("""
                {"studyUid":"1.2.840.10008.5.1.4.1.1.2.20261204120100","imageCount":1}
                """);
        assertFalse(c.acceptable());
        assertFalse(c.seriesValid());
    }

    @Test
    void StudyUID非法不允许回填() throws Exception {
        assertFalse(check("""
                {"studyUid":"abc","imageCount":1,
                 "series":[{"seriesNumber":1,"sopClass":"US Image Storage","instanceCount":1}]}
                """).acceptable());
        assertFalse(check("""
                {"studyUid":"","imageCount":1,
                 "series":[{"seriesNumber":1,"sopClass":"US Image Storage","instanceCount":1}]}
                """).acceptable());
        // 只有两段，不是合法 OID
        assertFalse(ImagingStudyMetadata.isDicomUid("1.2"));
    }

    @Test
    void instanceCount非法视为序列不可信() throws Exception {
        var c = check("""
                {"studyUid":"1.2.840.10008.5.1.4.1.1.2.20261204120200","imageCount":0,
                 "series":[{"seriesNumber":1,"sopClass":"DX Image Storage","instanceCount":0}]}
                """);
        assertFalse(c.acceptable());
    }
}
