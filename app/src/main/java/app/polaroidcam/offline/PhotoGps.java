package app.polaroidcam.offline;

import java.io.ByteArrayOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.zip.CRC32;

/**
 * Puts a GPS position into an image's metadata WITHOUT touching the pixels.
 *
 * Photos are never re-encoded here: the byte stream is copied verbatim and only
 * a metadata block is spliced in, so "no photo compression" still holds.
 *
 *   * JPEG -> one APP1 / "Exif" segment is inserted after the JFIF header; any
 *     previous Exif APP1 segment is dropped first so a file never ends up with
 *     two contradicting position blocks.
 *   * PNG  -> one "eXIf" chunk is inserted after IHDR (PNG has no APP segments;
 *     the chunk carries the same TIFF structure, minus the "Exif\0\0" header).
 *     This is what the page's canvas produces, so the saved Polaroid keeps the
 *     coordinates as well.
 *
 * The TIFF block holds GPSVersionID, GPSLatitude/Ref, GPSLongitude/Ref,
 * GPSTimeStamp, GPSDateStamp plus DateTimeOriginal/DateTimeDigitized/
 * OffsetTimeOriginal in the Exif sub-IFD, so the position is attributable to a
 * point in time and place rather than being a bare pair of numbers.
 */
public final class PhotoGps {

    private PhotoGps() {
    }

    /** Returns the image with the position added, or the input untouched on any problem. */
    static byte[] withLocation(byte[] image, String mime, double lat, double lon, long timeMillis) {
        if (image == null || image.length < 24) return image;
        if (lat < -90 || lat > 90 || lon < -180 || lon > 180) return image;
        try {
            byte[] tiff = buildTiff(lat, lon, timeMillis);
            if (isJpeg(image)) return insertIntoJpeg(image, tiff);
            if (isPng(image)) return insertIntoPng(image, tiff);
        } catch (Exception ignored) {
            // Metadata is a nice-to-have: never lose the photo over it.
        }
        return image;
    }

    private static boolean isJpeg(byte[] b) {
        return (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8;
    }

    private static boolean isPng(byte[] b) {
        return b.length > 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G'
                && b[4] == 0x0D && b[5] == 0x0A && b[6] == 0x1A && b[7] == 0x0A;
    }

    // ------------------------------------------------------------------ JPEG

    private static byte[] insertIntoJpeg(byte[] jpg, byte[] tiff) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(jpg.length + tiff.length + 64);
        out.write(jpg, 0, 2);                       // SOI

        // APP1 must follow the leading APP0/JFIF segment when there is one.
        int pos = 2;
        int insertAt = 2;
        while (pos + 4 <= jpg.length && (jpg[pos] & 0xFF) == 0xFF && (jpg[pos + 1] & 0xFF) == 0xE0) {
            int len = readInt2(jpg, pos + 2);
            if (len < 2 || pos + 2 + len > jpg.length) break;
            pos += 2 + len;
            insertAt = pos;
        }
        if (insertAt > 2) out.write(jpg, 2, insertAt - 2);

        writeApp1(out, tiff);

        int p = insertAt;
        while (p < jpg.length) {
            if (p + 1 >= jpg.length || (jpg[p] & 0xFF) != 0xFF) {
                out.write(jpg, p, jpg.length - p);
                break;
            }
            int marker = jpg[p + 1] & 0xFF;
            if (marker == 0xD8 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                out.write(jpg, p, 2);               // standalone marker
                p += 2;
                continue;
            }
            if (marker == 0xDA || p + 4 > jpg.length) {
                out.write(jpg, p, jpg.length - p);  // everything from SOS on is entropy data
                break;
            }
            int len = readInt2(jpg, p + 2);
            int end = p + 2 + len;
            if (len < 2 || end > jpg.length) {
                out.write(jpg, p, jpg.length - p);
                break;
            }
            boolean staleExif = marker == 0xE1 && hasExifHeader(jpg, p + 4, end - p - 4);
            if (!staleExif) out.write(jpg, p, end - p);
            p = end;
        }
        return out.toByteArray();
    }

    private static boolean hasExifHeader(byte[] b, int off, int len) {
        if (len < 6 || off + 6 > b.length) return false;
        String h = new String(b, off, 6, java.nio.charset.StandardCharsets.US_ASCII);
        return "Exif".equals(h.substring(0, 4)) && h.charAt(4) == 0 && h.charAt(5) == 0;
    }

    private static void writeApp1(ByteArrayOutputStream out, byte[] tiff) throws Exception {
        int len = 2 + 6 + tiff.length;
        if (len > 0xFFFF) throw new IllegalStateException("Exif block too large");
        out.write(0xFF);
        out.write(0xE1);
        out.write((len >> 8) & 0xFF);
        out.write(len & 0xFF);
        out.write("Exif".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        out.write(0);
        out.write(0);
        out.write(tiff);
    }

    // ------------------------------------------------------------------- PNG

    private static byte[] insertIntoPng(byte[] png, byte[] tiff) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(png.length + tiff.length + 32);
        out.write(png, 0, 8);                       // signature
        int pos = 8;
        boolean inserted = false;
        while (pos + 12 <= png.length) {
            int len = readInt4(png, pos);
            if (len < 0 || pos + 12 + len > png.length) return png;
            String type = new String(png, pos + 4, 4, java.nio.charset.StandardCharsets.US_ASCII);
            if (!"eXIf".equals(type)) out.write(png, pos, 12 + len);
            if (!inserted && "IHDR".equals(type)) {
                writeChunk(out, "eXIf", tiff);
                inserted = true;
            }
            pos += 12 + len;
            if ("IEND".equals(type)) break;
        }
        if (!inserted) return png;
        if (pos < png.length) out.write(png, pos, png.length - pos);
        return out.toByteArray();
    }

    private static void writeChunk(ByteArrayOutputStream out, String type, byte[] data) throws Exception {
        byte[] t = type.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        writeInt4(out, data.length);
        out.write(t);
        out.write(data);
        CRC32 crc = new CRC32();
        crc.update(t);
        crc.update(data);
        writeInt4(out, (int) crc.getValue());
    }

    // ------------------------------------------------------------------ TIFF

    /**
     * Builds the little-endian TIFF/Exif block.
     *
     * Layout (fixed offsets, sizes derived from the entry counts below):
     *   header 8 | IFD0 30 | ExifIFD 42 | GPS IFD 90 | strings 47 | rationals 72
     */
    private static byte[] buildTiff(double lat, double lon, long timeMillis) throws Exception {
        byte[] out = new byte[300];

        out[0] = 'I';
        out[1] = 'I';
        out[2] = 0x2A;
        out[3] = 0x00;
        putInt4(out, 4, 8);                          // offset of IFD0

        // ---- IFD0: pointers only
        int ifd0 = 8;
        putInt2(out, ifd0, 2);
        putIfdEntry(out, ifd0 + 2, 0x8769, 4, 1, 38);   // Exif IFD pointer
        putIfdEntry(out, ifd0 + 14, 0x8825, 4, 1, 68);  // GPS IFD pointer
        putInt4(out, ifd0 + 26, 0);                  // no next IFD

        SimpleDateFormat local = new SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US);
        SimpleDateFormat utc = new SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US);
        utc.setTimeZone(TimeZone.getTimeZone("UTC"));
        Date when = new Date(timeMillis);
        String localStamp = local.format(when);
        int offsetMin = TimeZone.getDefault().getOffset(timeMillis) / 60000;

        // ---- Exif IFD: 0x9003 DateTimeOriginal, 0x9004 DateTimeDigitized, 0x9011 OffsetTimeOriginal
        int exif = 38;
        putInt2(out, exif, 3);
        putIfdEntry(out, exif + 2, 0x9003, 2, 20, 170);
        putIfdEntry(out, exif + 14, 0x9004, 2, 20, 190);
        putIfdEntry(out, exif + 26, 0x9011, 2, 7, 210);
        putInt4(out, exif + 38, 0);
        putAscii(out, 170, localStamp + "\0");
        putAscii(out, 190, localStamp + "\0");
        putAscii(out, 210, String.format(Locale.US, "%s%02d:%02d",
                offsetMin < 0 ? "-" : "+", Math.abs(offsetMin) / 60, Math.abs(offsetMin) % 60) + "\0");

        // ---- GPS IFD
        int gps = 68;
        putInt2(out, gps, 7);
        // GPSVersionID 2.3.0.0: 4 bytes inline, so the value of the entry sits at
        // entry+8 = gps+10 and the "3" belongs at gps+11. Writing it to gps+8
        // lands in the count field instead (0x00030004) and corrupts the entry,
        // which real readers report as a truncated/corrupt Exif block.
        putIfdEntry(out, gps + 2, 0x0000, 1, 4, 0x00000002);
        out[gps + 11] = 3;
        putIfdEntry(out, gps + 14, 0x0001, 2, 2, lat < 0 ? 0x00000053 : 0x0000004E); // "S"/"N"
        putIfdEntry(out, gps + 26, 0x0002, 5, 3, 217);
        putIfdEntry(out, gps + 38, 0x0003, 2, 2, lon < 0 ? 0x00000057 : 0x00000045); // "W"/"E"
        putIfdEntry(out, gps + 50, 0x0004, 5, 3, 241);
        putIfdEntry(out, gps + 62, 0x0007, 5, 3, 265);
        putIfdEntry(out, gps + 74, 0x001D, 2, 11, 289);
        putInt4(out, gps + 86, 0);

        putRationals(out, 217, Math.abs(lat));
        putRationals(out, 241, Math.abs(lon));

        String utcStamp = utc.format(when);           // yyyy:MM:dd HH:mm:ss
        String[] parts = utcStamp.substring(11).split(":");
        for (int i = 0; i < 3; i++) {
            putRational(out, 265 + i * 8, Integer.parseInt(parts[i]), 1);
        }
        putAscii(out, 289, utcStamp.substring(0, 10) + "\0");

        return out;
    }

    private static void putIfdEntry(byte[] out, int at, int tag, int type, int count, int value) {
        putInt2(out, at, tag);
        putInt2(out, at + 2, type);
        putInt4(out, at + 4, count);
        putInt4(out, at + 8, value);
    }

    private static void putRationals(byte[] out, int at, double degrees) {
        int deg = (int) degrees;
        double minutesF = (degrees - deg) * 60;
        int min = (int) minutesF;
        long sec = Math.round((minutesF - min) * 60 * 10000);
        if (sec >= 600000) {
            sec = 0;
            min++;
        }
        if (min >= 60) {
            min = 0;
            deg++;
        }
        putRational(out, at, deg, 1);
        putRational(out, at + 8, min, 1);
        putRational(out, at + 16, (int) sec, 10000);
    }

    private static void putRational(byte[] out, int at, int num, int den) {
        putInt4(out, at, num);
        putInt4(out, at + 4, den);
    }

    private static void putAscii(byte[] out, int at, String s) {
        byte[] b = s.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(b, 0, out, at, b.length);
    }

    private static void putInt2(byte[] out, int at, int v) {
        out[at] = (byte) (v & 0xFF);
        out[at + 1] = (byte) ((v >> 8) & 0xFF);
    }

    private static void putInt4(byte[] out, int at, int v) {
        out[at] = (byte) (v & 0xFF);
        out[at + 1] = (byte) ((v >> 8) & 0xFF);
        out[at + 2] = (byte) ((v >> 16) & 0xFF);
        out[at + 3] = (byte) ((v >> 24) & 0xFF);
    }

    private static int readInt2(byte[] b, int at) {
        return ((b[at] & 0xFF) << 8) | (b[at + 1] & 0xFF);
    }

    private static int readInt4(byte[] b, int at) {
        return ((b[at] & 0xFF) << 24) | ((b[at + 1] & 0xFF) << 16)
                | ((b[at + 2] & 0xFF) << 8) | (b[at + 3] & 0xFF);
    }

    private static void writeInt4(ByteArrayOutputStream out, int v) {
        out.write((v >> 24) & 0xFF);
        out.write((v >> 16) & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }
}
