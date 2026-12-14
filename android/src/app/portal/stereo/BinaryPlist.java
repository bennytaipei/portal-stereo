package app.portal.stereo;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Self-contained Apple Binary Property List (bplist00) encoder and decoder
 * for AirPlay 2 RTSP /info, SETUP, RECORD, and command payloads.
 */
final class BinaryPlist {
    private static final byte[] MAGIC = "bplist00".getBytes(StandardCharsets.US_ASCII);

    // MARK: - Decoder

    static Object parse(byte[] data) {
        if (data == null || data.length < 40) return null;
        for (int i = 0; i < 8; i++) {
            if (data[i] != MAGIC[i]) return null;
        }
        ByteBuffer trailer = ByteBuffer.wrap(data, data.length - 32, 32).order(ByteOrder.BIG_ENDIAN);
        trailer.position(trailer.position() + 6); // 6 unused bytes
        int offsetIntSize = trailer.get() & 0xFF;
        int objectRefSize = trailer.get() & 0xFF;
        long numObjects = trailer.getLong();
        long topObject = trailer.getLong();
        long offsetTableOffset = trailer.getLong();

        if (numObjects <= 0 || numObjects > 10000 || offsetTableOffset < 8 || offsetTableOffset >= data.length - 32) {
            return null;
        }
        int[] offsets = new int[(int) numObjects];
        for (int i = 0; i < numObjects; i++) {
            int pos = (int) offsetTableOffset + i * offsetIntSize;
            offsets[i] = (int) readUInt(data, pos, offsetIntSize);
        }
        return parseObject(data, offsets, objectRefSize, (int) topObject, 0);
    }

    private static Object parseObject(byte[] data, int[] offsets, int refSize, int idx, int depth) {
        if (depth > 32 || idx < 0 || idx >= offsets.length) return null;
        int pos = offsets[idx];
        if (pos < 0 || pos >= data.length) return null;
        int marker = data[pos] & 0xFF;
        int type = (marker >> 4) & 0x0F;
        int info = marker & 0x0F;

        switch (type) {
            case 0x0: // singleton
                if (info == 0x08) return Boolean.FALSE;
                if (info == 0x09) return Boolean.TRUE;
                return null;
            case 0x1: { // integer (2^info bytes)
                int byteLen = 1 << info;
                if (pos + 1 + byteLen > data.length) return 0L;
                if (byteLen == 16) {
                    // 128-bit int: take low 64 bits
                    return readSInt64(data, pos + 1 + 8, 8);
                }
                return readUInt(data, pos + 1, byteLen);
            }
            case 0x2: { // real
                int byteLen = 1 << info;
                if (pos + 1 + byteLen > data.length) return 0.0;
                ByteBuffer bb = ByteBuffer.wrap(data, pos + 1, byteLen).order(ByteOrder.BIG_ENDIAN);
                if (byteLen == 4) return (double) bb.getFloat();
                if (byteLen == 8) return bb.getDouble();
                return 0.0;
            }
            case 0x4: { // data
                int[] lenAndPos = readLength(data, pos, info);
                int len = lenAndPos[0], start = lenAndPos[1];
                if (start + len > data.length) return new byte[0];
                return Arrays.copyOfRange(data, start, start + len);
            }
            case 0x5: { // ASCII string
                int[] lenAndPos = readLength(data, pos, info);
                int len = lenAndPos[0], start = lenAndPos[1];
                if (start + len > data.length) return "";
                return new String(data, start, len, StandardCharsets.US_ASCII);
            }
            case 0x6: { // UTF-16BE string
                int[] lenAndPos = readLength(data, pos, info);
                int chars = lenAndPos[0], start = lenAndPos[1];
                int byteLen = chars * 2;
                if (start + byteLen > data.length) return "";
                return new String(data, start, byteLen, StandardCharsets.UTF_16BE);
            }
            case 0xA: { // array
                int[] lenAndPos = readLength(data, pos, info);
                int count = lenAndPos[0], start = lenAndPos[1];
                List<Object> list = new ArrayList<>(Math.min(count, 256));
                for (int i = 0; i < count; i++) {
                    int ref = (int) readUInt(data, start + i * refSize, refSize);
                    list.add(parseObject(data, offsets, refSize, ref, depth + 1));
                }
                return list;
            }
            case 0xD: { // dict
                int[] lenAndPos = readLength(data, pos, info);
                int count = lenAndPos[0], start = lenAndPos[1];
                Map<String, Object> map = new LinkedHashMap<>();
                for (int i = 0; i < count; i++) {
                    int keyRef = (int) readUInt(data, start + i * refSize, refSize);
                    int valRef = (int) readUInt(data, start + (count + i) * refSize, refSize);
                    Object k = parseObject(data, offsets, refSize, keyRef, depth + 1);
                    Object v = parseObject(data, offsets, refSize, valRef, depth + 1);
                    if (k != null) map.put(String.valueOf(k), v);
                }
                return map;
            }
            default:
                return null;
        }
    }

    private static int[] readLength(byte[] data, int pos, int info) {
        if (info != 0x0F) return new int[]{info, pos + 1};
        int intMarker = data[pos + 1] & 0xFF;
        int byteLen = 1 << (intMarker & 0x0F);
        int len = (int) readUInt(data, pos + 2, byteLen);
        return new int[]{len, pos + 2 + byteLen};
    }

    private static long readUInt(byte[] data, int pos, int len) {
        long v = 0;
        for (int i = 0; i < len && pos + i < data.length; i++) {
            v = (v << 8) | (data[pos + i] & 0xFFL);
        }
        return v;
    }

    private static long readSInt64(byte[] data, int pos, int len) {
        return readUInt(data, pos, len);
    }

    // MARK: - Encoder

    static byte[] encode(Object root) {
        List<Object> objects = new ArrayList<>();
        flatten(root, objects);
        int count = objects.size();
        int refSize = (count < 256) ? 1 : 2;

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(MAGIC, 0, 8);

        int[] offsets = new int[count];
        for (int i = 0; i < count; i++) {
            offsets[i] = out.size();
            writeObject(out, objects.get(i), objects, refSize);
        }

        int offsetTablePos = out.size();
        int offsetIntSize = (offsetTablePos < 256) ? 1 : (offsetTablePos < 65536 ? 2 : 4);
        for (int off : offsets) {
            writeUInt(out, off, offsetIntSize);
        }

        // 32-byte trailer
        ByteBuffer trailer = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN);
        trailer.put(new byte[6]);
        trailer.put((byte) offsetIntSize);
        trailer.put((byte) refSize);
        trailer.putLong(count);
        trailer.putLong(0); // top object is always index 0
        trailer.putLong(offsetTablePos);
        byte[] tr = trailer.array();
        out.write(tr, 0, tr.length);
        return out.toByteArray();
    }

    @SuppressWarnings("unchecked")
    private static void flatten(Object obj, List<Object> list) {
        list.add(obj);
        if (obj instanceof List) {
            for (Object item : (List<Object>) obj) flatten(item, list);
        } else if (obj instanceof Map) {
            Map<String, Object> map = (Map<String, Object>) obj;
            for (String k : map.keySet()) list.add(k);
            for (Object v : map.values()) flatten(v, list);
        }
    }

    private static int indexOfIdentity(List<Object> list, Object target) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i) == target) return i;
        }
        return list.indexOf(target);
    }

    @SuppressWarnings("unchecked")
    private static void writeObject(ByteArrayOutputStream out, Object obj, List<Object> all, int refSize) {
        if (obj == null) {
            out.write(0x00);
        } else if (obj instanceof Boolean) {
            out.write(((Boolean) obj) ? 0x09 : 0x08);
        } else if (obj instanceof Integer || obj instanceof Long) {
            long v = ((Number) obj).longValue();
            if (v >= 0 && v < 256) {
                out.write(0x10);
                out.write((int) v);
            } else if (v >= 0 && v < 65536) {
                out.write(0x11);
                writeUInt(out, v, 2);
            } else if (v >= 0 && v <= 0xFFFFFFFFL) {
                out.write(0x12);
                writeUInt(out, v, 4);
            } else {
                out.write(0x13);
                writeUInt(out, v, 8);
            }
        } else if (obj instanceof Float || obj instanceof Double) {
            out.write(0x23);
            long bits = Double.doubleToRawLongBits(((Number) obj).doubleValue());
            writeUInt(out, bits, 8);
        } else if (obj instanceof byte[]) {
            byte[] b = (byte[]) obj;
            writeHeader(out, 0x40, b.length);
            out.write(b, 0, b.length);
        } else if (obj instanceof String) {
            String s = (String) obj;
            boolean ascii = true;
            for (int i = 0; i < s.length(); i++) {
                if (s.charAt(i) > 0x7F) { ascii = false; break; }
            }
            if (ascii) {
                byte[] b = s.getBytes(StandardCharsets.US_ASCII);
                writeHeader(out, 0x50, b.length);
                out.write(b, 0, b.length);
            } else {
                byte[] b = s.getBytes(StandardCharsets.UTF_16BE);
                writeHeader(out, 0x60, s.length());
                out.write(b, 0, b.length);
            }
        } else if (obj instanceof List) {
            List<Object> l = (List<Object>) obj;
            writeHeader(out, 0xA0, l.size());
            for (Object item : l) {
                writeUInt(out, indexOfIdentity(all, item), refSize);
            }
        } else if (obj instanceof Map) {
            Map<String, Object> m = (Map<String, Object>) obj;
            writeHeader(out, 0xD0, m.size());
            for (String k : m.keySet()) {
                writeUInt(out, indexOfIdentity(all, k), refSize);
            }
            for (Object v : m.values()) {
                writeUInt(out, indexOfIdentity(all, v), refSize);
            }
        }
    }

    private static void writeHeader(ByteArrayOutputStream out, int typeHi, int len) {
        if (len < 15) {
            out.write(typeHi | len);
        } else if (len < 256) {
            out.write(typeHi | 0x0F);
            out.write(0x10);
            out.write(len);
        } else if (len < 65536) {
            out.write(typeHi | 0x0F);
            out.write(0x11);
            writeUInt(out, len, 2);
        } else {
            out.write(typeHi | 0x0F);
            out.write(0x12);
            writeUInt(out, len, 4);
        }
    }

    private static void writeUInt(ByteArrayOutputStream out, long val, int byteLen) {
        for (int i = byteLen - 1; i >= 0; i--) {
            out.write((int) ((val >> (i * 8)) & 0xFF));
        }
    }
}
