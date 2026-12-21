package io.github.xsend.core;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

import java.util.EnumMap;
import java.util.Map;

public final class QrCode {
    private QrCode() {}

    public static boolean[][] matrix(String content) throws XsendException {
        if (content == null || content.isEmpty()) throw new XsendException("bad_message", "QR content is empty");
        try {
            Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
            hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
            hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
            hints.put(EncodeHintType.MARGIN, 1);
            BitMatrix bits = new QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0, hints);
            boolean[][] result = new boolean[bits.getHeight()][bits.getWidth()];
            for (int y = 0; y < bits.getHeight(); y++) {
                for (int x = 0; x < bits.getWidth(); x++) result[y][x] = bits.get(x, y);
            }
            return result;
        } catch (Exception e) {
            throw new XsendException("qr_error", "Could not generate QR code", e);
        }
    }
}
