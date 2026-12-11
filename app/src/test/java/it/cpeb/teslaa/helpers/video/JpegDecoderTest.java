package it.cpeb.teslaa.helpers.video;

import org.junit.Test;
import static org.junit.Assert.*;

public class JpegDecoderTest {
    @Test public void codecConfigAcceptsBothAnnexBPrefixesWithAHeader() {
        assertTrue(JpegDecoder.hasAnnexBPrefix(new byte[]{0,1,0,0,1,103},2));
        assertTrue(JpegDecoder.hasAnnexBPrefix(new byte[]{0,1,0,0,0,1,103},2));
        assertFalse(JpegDecoder.hasAnnexBPrefix(new byte[]{0,1,0,0,1},2));
        assertFalse(JpegDecoder.hasAnnexBPrefix(new byte[]{0,1,0,0,0,1},2));
        assertFalse(JpegDecoder.hasAnnexBPrefix(new byte[]{0,1,0,0,0,2,103},2));
        assertFalse(JpegDecoder.hasAnnexBPrefix(null,2));
    }
}
