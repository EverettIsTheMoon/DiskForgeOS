package com.discforge.remote;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.json.JSONException;
import org.json.JSONObject;

/** Talks to the DiscForge PC. No Android classes, so it can be tested on a computer. */
final class Api {
    /** A file to upload, opened only when it is sent. */
    interface Source {
        InputStream open() throws IOException;
    }

    interface Progress {
        void sent(long bytes);
    }

    static final class Part {
        final String field, filename;
        final Source source;

        Part(String field, String filename, Source source) {
            this.field = field;
            this.filename = filename;
            this.source = source;
        }
    }

    private final String base, token;

    Api(String address, String token) throws IOException {
        this.base = normalize(address);
        this.token = token.trim();
    }

    /** Accepts "192.168.1.50", "pc:8080" or a full URL. */
    static String normalize(String address) throws IOException {
        String s = address.trim();
        if (s.isEmpty()) throw new IOException("Enter the PC address first.");
        if (!s.contains("://")) s = "http://" + s;
        URL url = new URL(s);
        int port = url.getPort();
        if (port == -1) port = url.getProtocol().equals("https") ? 443 : 8080;
        return url.getProtocol() + "://" + url.getHost() + ":" + port;
    }

    private HttpURLConnection open(String method, String path) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(base + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(8000);
        c.setReadTimeout(90000);
        c.setRequestProperty("Authorization", "Bearer " + token);
        return c;
    }

    JSONObject get(String path) throws IOException {
        return read(open("GET", path));
    }

    JSONObject delete(String path) throws IOException {
        return read(open("DELETE", path));
    }

    JSONObject post(String path, JSONObject body) throws IOException {
        HttpURLConnection c = open("POST", path);
        byte[] data = body.toString().getBytes("UTF-8");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.setFixedLengthStreamingMode(data.length);
        try (OutputStream out = c.getOutputStream()) {
            out.write(data);
        }
        return read(c);
    }

    /** Streams the files, so a large album never has to fit in the phone's memory. */
    JSONObject upload(Map<String, String> fields, List<Part> files, Progress progress) throws IOException {
        // Fail fast on a wrong token or address, before sending hundreds of megabytes.
        get("/api/burn");
        String boundary = "DiscForge" + UUID.randomUUID().toString().replace("-", "");
        HttpURLConnection c = open("POST", "/api/upload");
        c.setReadTimeout(600000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        c.setChunkedStreamingMode(65536);
        try (OutputStream out = c.getOutputStream()) {
            for (Map.Entry<String, String> f : fields.entrySet()) {
                text(out, "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + f.getKey()
                        + "\"\r\n\r\n" + f.getValue() + "\r\n");
            }
            long sent = 0;
            byte[] buf = new byte[65536];
            for (Part p : files) {
                text(out, "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + p.field
                        + "\"; filename=\"" + p.filename.replaceAll("[\"\\r\\n\\\\]", "_")
                        + "\"\r\nContent-Type: application/octet-stream\r\n\r\n");
                try (InputStream in = p.source.open()) {
                    if (in == null) throw new IOException("Cannot open " + p.filename);
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        out.write(buf, 0, n);
                        sent += n;
                        progress.sent(sent);
                    }
                }
                text(out, "\r\n");
            }
            text(out, "--" + boundary + "--\r\n");
        } catch (IOException e) {
            // The PC may have refused early (wrong token, disk full); prefer its explanation.
            try {
                if (c.getResponseCode() >= 400) return read(c);
            } catch (IOException ignored) {
                if (ignored.getMessage() != null && !ignored.getMessage().isEmpty()) throw ignored;
            }
            throw e;
        }
        return read(c);
    }

    private static void text(OutputStream out, String s) throws IOException {
        out.write(s.getBytes("UTF-8"));
    }

    private JSONObject read(HttpURLConnection c) throws IOException {
        try {
            int code = c.getResponseCode();
            InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (in != null) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) bytes.write(buf, 0, n);
                in.close();
            }
            JSONObject json;
            try {
                json = new JSONObject(bytes.toString("UTF-8"));
            } catch (JSONException e) {
                if (code == 401) throw new IOException("Wrong pairing token.");
                throw new IOException("That address did not answer like a DiscForge PC (HTTP " + code + ").");
            }
            if (code >= 400) throw new IOException(json.optString("error", "Request failed (HTTP " + code + ")."));
            return json;
        } catch (java.net.ConnectException | java.net.SocketTimeoutException | java.net.UnknownHostException e) {
            throw new IOException("Cannot reach the PC. Check the address and that both are on the same Wi-Fi.");
        }
    }
}
