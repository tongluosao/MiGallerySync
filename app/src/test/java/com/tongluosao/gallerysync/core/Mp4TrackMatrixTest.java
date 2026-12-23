package com.tongluosao.gallerysync.core;

import org.junit.Test;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.*;

public class Mp4TrackMatrixTest {
    private static byte[] box(String type, byte[]... parts) {
        int n = 8;
        for (byte[] part : parts) n += part.length;
        ByteBuffer b = ByteBuffer.allocate(n).putInt(n).put(type.getBytes(StandardCharsets.US_ASCII));
        for (byte[] part : parts) b.put(part);
        return b.array();
    }

    private static byte[] track(int version, int[] matrix, boolean video) {
        int offset = version == 1 ? 52 : 40;
        ByteBuffer header = ByteBuffer.allocate(offset + 44);
        header.put((byte) version);
        header.position(offset);
        header.putInt(matrix[0] << 16).putInt(matrix[1] << 16).putInt(0);
        header.putInt(matrix[2] << 16).putInt(matrix[3] << 16).putInt(0);
        header.putInt(0).putInt(0).putInt(1 << 30);
        header.putInt(video ? 96 << 16 : 0).putInt(video ? 64 << 16 : 0);
        return box("trak", box("tkhd", header.array()), box("mdia",
                box("hdlr", new byte[8], (video ? "vide" : "soun").getBytes(StandardCharsets.US_ASCII))));
    }

    @Test public void signedDisplayMatricesAndTrailingAudioTrack() throws Exception {
        int[][] matrices = {{1,0,0,1}, {0,1,-1,0}, {-1,0,0,-1}, {0,-1,1,0}, {-1,0,0,1}};
        File video = File.createTempFile("matrix", ".mp4");
        try {
            for (int version : new int[]{0,1}) {
                for (int i = 0; i < matrices.length; i++) {
                    Files.write(video.toPath(), box("moov", track(version, matrices[i], true),
                            track(0, matrices[0], false)));
                    Mp4Info.Info info = Mp4Info.read(video);
                    assertNotNull(info);
                    assertEquals(Integer.valueOf(96), info.videoWidth);
                    assertEquals(Integer.valueOf(64), info.videoHeight);
                    assertEquals(i == 4 ? null : Integer.valueOf(i * 90), info.rotation);
                }
            }
        } finally {
            Files.deleteIfExists(video.toPath());
        }
    }
}
