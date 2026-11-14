package com.example.schematic;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Minimal multipart/form-data parser for small, fully buffered request bodies.
 */
final class MultipartParser {

    record Part(String name, String fileName, String contentType, byte[] data) { }

    private static final Pattern BOUNDARY = Pattern.compile("boundary=(?:\"([^\"]+)\"|([^;\\s]+))", Pattern.CASE_INSENSITIVE);
    private static final Pattern NAME = Pattern.compile("(?:^|;)\\s*name=\"([^\"]*)\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern FILENAME = Pattern.compile("(?:^|;)\\s*filename=\"([^\"]*)\"", Pattern.CASE_INSENSITIVE);
    private static final byte[] CRLF = {'\r', '\n'};
    private static final byte[] HEADER_END = {'\r', '\n', '\r', '\n'};

    private MultipartParser() {
    }

    static String boundary(String contentType) {
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith("multipart/form-data")) {
            throw new IllegalArgumentException("Expected a multipart/form-data request.");
        }
        Matcher m = BOUNDARY.matcher(contentType);
        if (!m.find()) {
            throw new IllegalArgumentException("Multipart boundary is missing.");
        }
        return m.group(1) != null ? m.group(1) : m.group(2);
    }

    /** Returns parts keyed by form field name; later duplicates overwrite earlier ones. */
    static Map<String, Part> parse(byte[] body, String boundary) {
        byte[] delimiter = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        byte[] partSeparator = ("\r\n--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        Map<String, Part> parts = new LinkedHashMap<>();

        int pos = indexOf(body, delimiter, 0);
        if (pos < 0) {
            throw new IllegalArgumentException("Malformed multipart body: boundary not found.");
        }
        pos += delimiter.length;

        while (true) {
            if (startsWith(body, pos, new byte[]{'-', '-'})) {
                return parts;
            }
            if (!startsWith(body, pos, CRLF)) {
                throw new IllegalArgumentException("Malformed multipart body: expected line break after boundary.");
            }
            pos += CRLF.length;

            int headerEnd = indexOf(body, HEADER_END, pos);
            if (headerEnd < 0) {
                throw new IllegalArgumentException("Malformed multipart body: part headers are not terminated.");
            }
            String headerBlock = new String(body, pos, headerEnd - pos, StandardCharsets.UTF_8);
            int contentStart = headerEnd + HEADER_END.length;
            int contentEnd = indexOf(body, partSeparator, contentStart);
            if (contentEnd < 0) {
                throw new IllegalArgumentException("Malformed multipart body: closing boundary not found.");
            }

            String disposition = null;
            String contentType = null;
            for (String line : headerBlock.split("\r\n")) {
                int colon = line.indexOf(':');
                if (colon < 0) {
                    continue;
                }
                String key = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String value = line.substring(colon + 1).trim();
                if (key.equals("content-disposition")) {
                    disposition = value;
                } else if (key.equals("content-type")) {
                    contentType = value;
                }
            }

            if (disposition != null) {
                Matcher name = NAME.matcher(disposition);
                if (name.find()) {
                    Matcher fileName = FILENAME.matcher(disposition);
                    byte[] data = new byte[contentEnd - contentStart];
                    System.arraycopy(body, contentStart, data, 0, data.length);
                    parts.put(name.group(1), new Part(name.group(1),
                            fileName.find() ? fileName.group(1) : null, contentType, data));
                }
            }
            pos = contentEnd + partSeparator.length;
        }
    }

    private static boolean startsWith(byte[] data, int offset, byte[] prefix) {
        if (offset + prefix.length > data.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (data[offset + i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static int indexOf(byte[] data, byte[] pattern, int from) {
        outer:
        for (int i = Math.max(from, 0); i <= data.length - pattern.length; i++) {
            for (int j = 0; j < pattern.length; j++) {
                if (data[i + j] != pattern[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }
}
