package io.github.xsend.core;

import com.google.gson.JsonObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;

final class FrameChannel {
    private static final int IO_BUFFER = 64 * 1024;
    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;

    FrameChannel(Socket socket) throws IOException {
        this.socket = socket;
        this.in = new BufferedInputStream(socket.getInputStream(), IO_BUFFER);
        this.out = new BufferedOutputStream(socket.getOutputStream(), IO_BUFFER);
    }

    void writeJson(JsonObject json) throws IOException, XsendException {
        byte[] payload = Json.bytes(json);
        if (payload.length + 1 > Protocol.MAX_CONTROL_FRAME) {
            throw new XsendException("bad_message", "Control frame is too large");
        }
        writeFrame(Protocol.KIND_JSON, payload, 0, payload.length);
    }

    void writeData(byte[] data, int offset, int length) throws IOException, XsendException {
        if (length < 0 || length > Protocol.MAX_DATA_FRAME) {
            throw new XsendException("bad_message", "Data frame is too large");
        }
        writeFrame(Protocol.KIND_DATA, data, offset, length);
    }

    private void writeFrame(int kind, byte[] payload, int offset, int length) throws IOException {
        int frameLength = length + 1;
        out.write((frameLength >>> 24) & 0xFF);
        out.write((frameLength >>> 16) & 0xFF);
        out.write((frameLength >>> 8) & 0xFF);
        out.write(frameLength & 0xFF);
        out.write(kind);
        if (length > 0) out.write(payload, offset, length);
        out.flush();
    }

    Frame readFrame() throws IOException, XsendException {
        int first = in.read();
        if (first < 0) throw new EOFException("Connection closed");
        int b2 = readByte();
        int b3 = readByte();
        int b4 = readByte();
        int frameLength = (first << 24) | (b2 << 16) | (b3 << 8) | b4;
        if (frameLength < 1 || frameLength > Protocol.MAX_CONTROL_FRAME) {
            throw new XsendException("bad_message", "Invalid frame length: " + frameLength);
        }
        int kind = readByte();
        int payloadLength = frameLength - 1;
        if (kind == Protocol.KIND_DATA) {
            if (payloadLength > Protocol.MAX_DATA_FRAME) {
                throw new XsendException("bad_message", "Data frame is too large");
            }
        } else if (kind != Protocol.KIND_JSON) {
            throw new XsendException("bad_message", "Unknown frame kind: " + kind);
        }
        byte[] payload = new byte[payloadLength];
        readFully(payload, 0, payloadLength);
        return new Frame(kind, payload);
    }

    private int readByte() throws IOException {
        int value = in.read();
        if (value < 0) throw new EOFException("Unexpected end of stream");
        return value;
    }

    private void readFully(byte[] buffer, int offset, int length) throws IOException {
        int remaining = length;
        while (remaining > 0) {
            int read = in.read(buffer, offset, remaining);
            if (read < 0) throw new EOFException("Unexpected end of stream");
            offset += read;
            remaining -= read;
        }
    }

    void close() {
        try { socket.close(); } catch (IOException ignored) {}
    }

    static final class Frame {
        final int kind;
        final byte[] payload;

        Frame(int kind, byte[] payload) {
            this.kind = kind;
            this.payload = payload;
        }

        JsonObject json() throws XsendException {
            if (kind != Protocol.KIND_JSON) {
                throw new XsendException("bad_message", "Expected a JSON control frame");
            }
            return Json.parseObject(payload);
        }
    }
}
