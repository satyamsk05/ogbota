package com.personalcloud.fileserver;

import android.content.Context;
import android.os.Environment;
import android.webkit.MimeTypeMap;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import fi.iki.elonen.NanoHTTPD;

public class FileServer extends NanoHTTPD {

    private static final String SESSION_COOKIE = "pc_session";
    private static final long SESSION_TTL_MS = 24L * 60L * 60L * 1000L;
    private static final long RATE_LIMIT_WINDOW_MS = 60_000L;
    private static final int MAX_LOGIN_ATTEMPTS_PER_WINDOW = 5;
    private static final int COPY_BUFFER_SIZE = 64 * 1024;
    private static final Pattern RANGE_PATTERN = Pattern.compile("bytes=(\\d*)-(\\d*)");

    private final File rootDir;
    private final PrefsManager prefs;
    private final SecureRandom secureRandom = new SecureRandom();
    private final ConcurrentHashMap<String, Long> sessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Deque<Long>> failedAttempts = new ConcurrentHashMap<>();
    private volatile String publicTunnelHost = "";

    public FileServer(Context context, String host, int port) throws IOException {
        super(host, port);
        this.prefs = new PrefsManager(context);
        File candidate = new File(AppConfig.ROOT_STORAGE_PATH);
        if (!candidate.exists() || !candidate.isDirectory()) {
            File ext = Environment.getExternalStorageDirectory();
            if (ext != null && ext.exists()) {
                candidate = ext;
            }
        }
        this.rootDir = candidate.getCanonicalFile();
    }

    public void setPublicTunnelUrl(String url) {
        this.publicTunnelHost = normalizeHost(url);
    }

    @Override
    public Response serve(IHTTPSession session) {
        try {
            cleanupExpiredSessions();
            String uri = session.getUri();
            Method method = session.getMethod();

            if ("/login".equals(uri)) {
                if (method == Method.GET) {
                    if (isAuthenticated(session)) {
                        return redirect("/");
                    }
                    return withSecurityHeaders(
                            newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8",
                                    buildLoginHtml(null)));
                }
                if (method == Method.POST) {
                    return handleLoginPost(session);
                }
                return methodNotAllowed();
            }

            if ("/logout".equals(uri) && method == Method.POST) {
                if (!passesOriginCheck(session)) {
                    return plainError(Response.Status.FORBIDDEN, "Invalid request origin");
                }
                String token = extractSessionToken(session);
                if (token != null) {
                    sessions.remove(token);
                }
                Response res = redirect("/login");
                res.addHeader("Set-Cookie", buildCookieHeader("", 0, isSecureRequest(session)));
                return res;
            }

            // Authentication gate for all protected routes
            if (!isAuthenticated(session)) {
                if (uri.startsWith("/api/") || "/upload".equals(uri) || "/mkdir".equals(uri)) {
                    return jsonError(Response.Status.UNAUTHORIZED, "Authentication required");
                }
                return redirect("/login");
            }

            if (method == Method.GET && "/".equals(uri)) {
                return withSecurityHeaders(
                        newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8",
                                buildBrowserHtml()));
            }
            if (method == Method.GET && "/api/files".equals(uri)) {
                return handleListFiles(session);
            }
            if (method == Method.GET && "/download".equals(uri)) {
                return handleDownload(session);
            }
            if (method == Method.GET && "/stream".equals(uri)) {
                return handleStream(session);
            }
            if (method == Method.POST && "/upload".equals(uri)) {
                if (!passesOriginCheck(session)) {
                    return jsonError(Response.Status.FORBIDDEN, "Invalid request origin");
                }
                return handleUpload(session);
            }
            if (method == Method.POST && "/mkdir".equals(uri)) {
                if (!passesOriginCheck(session)) {
                    return jsonError(Response.Status.FORBIDDEN, "Invalid request origin");
                }
                return handleMkdir(session);
            }

            return plainError(Response.Status.NOT_FOUND, "Not found");
        } catch (SecurityException e) {
            return plainError(Response.Status.FORBIDDEN, "Access denied");
        } catch (Exception e) {
            return plainError(Response.Status.INTERNAL_ERROR, "Server error");
        }
    }

    private Response handleLoginPost(IHTTPSession session) {
        if (!passesOriginCheck(session)) {
            return withSecurityHeaders(newFixedLengthResponse(
                    Response.Status.FORBIDDEN, "text/html; charset=utf-8",
                    buildLoginHtml("Invalid request origin.")));
        }

        String clientKey = getClientIp(session);
        if (isRateLimited(clientKey)) {
            return withSecurityHeaders(newFixedLengthResponse(
                    customStatus(429, "Too Many Requests"), "text/html; charset=utf-8",
                    buildLoginHtml("Too many failed attempts. Please wait a minute and try again.")));
        }

        Map<String, String> files = new HashMap<>();
        try {
            session.parseBody(files);
        } catch (IOException | ResponseException e) {
            return withSecurityHeaders(newFixedLengthResponse(
                    Response.Status.BAD_REQUEST, "text/html; charset=utf-8",
                    buildLoginHtml("Malformed login request.")));
        }

        String password = extractFormParam(session, files, "password");
        if (password.isEmpty()) {
            return withSecurityHeaders(newFixedLengthResponse(
                    Response.Status.UNAUTHORIZED, "text/html; charset=utf-8",
                    buildLoginHtml("Please enter your password.")));
        }

        if (prefs.verifyPassword(password)) {
            failedAttempts.remove(clientKey);
            String token = generateSessionToken();
            sessions.put(token, System.currentTimeMillis() + SESSION_TTL_MS);
            Response res = redirect("/");
            res.addHeader("Set-Cookie",
                    buildCookieHeader(token, SESSION_TTL_MS / 1000L, isSecureRequest(session)));
            return res;
        }

        recordFailedAttempt(clientKey);
        return withSecurityHeaders(newFixedLengthResponse(
                Response.Status.UNAUTHORIZED, "text/html; charset=utf-8",
                buildLoginHtml("Incorrect password. Check the password set in app Settings (default: ChangeMe123!).")));
    }

    private Response handleListFiles(IHTTPSession session) throws IOException, JSONException {
        String relPath = getQueryParam(session, "path");
        File dir = resolveSafeFile(relPath);
        if (!dir.exists() || !dir.isDirectory()) {
            return jsonError(Response.Status.NOT_FOUND, "Directory not found");
        }

        File[] children = dir.listFiles();
        if (children == null) {
            return jsonError(Response.Status.FORBIDDEN,
                    "Cannot read storage folder. Open PocketCloud app and grant All Files Access.");
        }

        Arrays.sort(children, Comparator
                .comparing((File f) -> !f.isDirectory())
                .thenComparing(f -> {
                    String n = f.getName();
                    return n == null ? "" : n.toLowerCase(Locale.ROOT);
                }));

        JSONArray items = new JSONArray();
        for (File f : children) {
            try {
                if (f == null || !f.canRead()) continue;
                String itemRel = toRelativePath(f);
                String name = f.getName();
                if (name == null || name.isEmpty()) continue;
                boolean isDir = f.isDirectory();
                String mime = isDir ? "inode/directory" : detectMimeType(name);
                JSONObject obj = new JSONObject();
                obj.put("name", name);
                obj.put("path", itemRel);
                obj.put("isDir", isDir);
                obj.put("size", isDir ? 0L : f.length());
                obj.put("modified", f.lastModified());
                obj.put("mime", mime);
                obj.put("kind", classifyKind(isDir, name, mime));
                items.put(obj);
            } catch (SecurityException | IOException | JSONException ignored) {
                // Skip unreadable or out-of-root entries instead of breaking the whole folder
            }
        }

        JSONObject payload = new JSONObject();
        payload.put("path", toRelativePath(dir));
        payload.put("items", items);
        return withSecurityHeaders(
                newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8",
                        payload.toString()));
    }

    private Response handleDownload(IHTTPSession session) throws IOException {
        File file = resolveSafeFile(getQueryParam(session, "path"));
        if (!file.exists() || !file.isFile() || !file.canRead()) {
            return plainError(Response.Status.NOT_FOUND, "File not found");
        }
        FileInputStream fis = new FileInputStream(file);
        String mime = "application/octet-stream";
        Response res = newFixedLengthResponse(Response.Status.OK, mime, fis, file.length());
        res.addHeader("Content-Disposition", buildContentDisposition("attachment", file.getName()));
        res.addHeader("Accept-Ranges", "bytes");
        return withSecurityHeaders(res);
    }

    private Response handleStream(IHTTPSession session) throws IOException {
        File file = resolveSafeFile(getQueryParam(session, "path"));
        if (!file.exists() || !file.isFile() || !file.canRead()) {
            return plainError(Response.Status.NOT_FOUND, "File not found");
        }

        long fileLength = file.length();
        String mime = detectMimeType(file.getName());
        boolean forceAttachment = isActiveHtmlOrSvg(file.getName(), mime);
        String rangeHeader = session.getHeaders().get("range");

        if (rangeHeader != null && rangeHeader.trim().startsWith("bytes=")) {
            Matcher m = RANGE_PATTERN.matcher(rangeHeader.trim());
            if (!m.matches()) {
                return rangeNotSatisfiable(fileLength);
            }
            String startStr = m.group(1);
            String endStr = m.group(2);
            long start;
            long end;

            try {
                if (startStr.isEmpty() && endStr.isEmpty()) {
                    return rangeNotSatisfiable(fileLength);
                } else if (startStr.isEmpty()) {
                    long suffix = Long.parseLong(endStr);
                    if (suffix <= 0) return rangeNotSatisfiable(fileLength);
                    start = Math.max(0L, fileLength - suffix);
                    end = fileLength - 1L;
                } else {
                    start = Long.parseLong(startStr);
                    end = endStr.isEmpty() ? fileLength - 1L : Math.min(Long.parseLong(endStr), fileLength - 1L);
                }
            } catch (NumberFormatException e) {
                return rangeNotSatisfiable(fileLength);
            }

            if (start < 0 || start >= fileLength || start > end) {
                return rangeNotSatisfiable(fileLength);
            }

            long contentLength = (end - start) + 1L;
            InputStream stream = new BoundedFileInputStream(file, start, contentLength);
            Response res = newFixedLengthResponse(
                    Response.Status.PARTIAL_CONTENT,
                    forceAttachment ? "application/octet-stream" : mime,
                    stream,
                    contentLength);
            res.addHeader("Accept-Ranges", "bytes");
            res.addHeader("Content-Range", "bytes " + start + "-" + end + "/" + fileLength);
            if (forceAttachment) {
                res.addHeader("Content-Disposition", buildContentDisposition("attachment", file.getName()));
            }
            return withSecurityHeaders(res);
        }

        FileInputStream fis = new FileInputStream(file);
        Response res = newFixedLengthResponse(
                Response.Status.OK,
                forceAttachment ? "application/octet-stream" : mime,
                fis,
                fileLength);
        res.addHeader("Accept-Ranges", "bytes");
        if (forceAttachment) {
            res.addHeader("Content-Disposition", buildContentDisposition("attachment", file.getName()));
        }
        return withSecurityHeaders(res);
    }

    private Response handleUpload(IHTTPSession session) throws IOException, JSONException {
        String relDir = getQueryParam(session, "path");
        File targetDir = resolveSafeFile(relDir);
        if (!targetDir.exists() || !targetDir.isDirectory()) {
            return jsonError(Response.Status.NOT_FOUND, "Target folder not found");
        }

        Map<String, String> tempFiles = new HashMap<>();
        try {
            session.parseBody(tempFiles);
        } catch (IOException | ResponseException e) {
            return jsonError(Response.Status.BAD_REQUEST, "Failed to parse upload body");
        }

        if (tempFiles.isEmpty()) {
            return jsonError(Response.Status.BAD_REQUEST, "No file received");
        }

        Map<String, List<String>> params = session.getParameters();
        JSONArray savedNames = new JSONArray();
        File canonicalDir = targetDir.getCanonicalFile();
        String dirPrefix = canonicalDir.getPath().endsWith(File.separator)
                ? canonicalDir.getPath()
                : canonicalDir.getPath() + File.separator;

        for (Map.Entry<String, String> entry : tempFiles.entrySet()) {
            String fieldName = entry.getKey();
            String tempPath = entry.getValue();
            if ("postData".equals(fieldName)) continue;

            File tempFile = new File(tempPath);
            if (!tempFile.exists() || !tempFile.isFile()) continue;

            String originalName = null;
            List<String> nameValues = params.get(fieldName);
            if (nameValues != null && !nameValues.isEmpty()) {
                originalName = nameValues.get(0);
            }
            String safeName = sanitizeFilename(originalName);
            if (safeName == null) {
                safeName = "upload_" + System.currentTimeMillis();
            }

            File destFile = uniqueDestinationFile(canonicalDir, safeName);
            if (!destFile.getCanonicalPath().startsWith(dirPrefix)) {
                throw new SecurityException("Upload destination escaped target directory");
            }

            try (InputStream in = new BufferedInputStream(new FileInputStream(tempFile), COPY_BUFFER_SIZE);
                 BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(destFile), COPY_BUFFER_SIZE)) {
                byte[] buf = new byte[COPY_BUFFER_SIZE];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                out.flush();
                savedNames.put(destFile.getName());
            } finally {
                //noinspection ResultOfMethodCallIgnored
                tempFile.delete();
            }
        }

        JSONObject payload = new JSONObject();
        payload.put("ok", true);
        payload.put("uploaded", savedNames);
        return withSecurityHeaders(
                newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8",
                        payload.toString()));
    }

    private Response handleMkdir(IHTTPSession session) throws IOException, JSONException {
        Map<String, String> files = new HashMap<>();
        try {
            session.parseBody(files);
        } catch (IOException | ResponseException e) {
            return jsonError(Response.Status.BAD_REQUEST, "Malformed request");
        }
        String parentRel = getQueryParam(session, "path");
        String folderName = sanitizeFilename(extractFormParam(session, files, "name"));
        if (folderName == null) {
            return jsonError(Response.Status.BAD_REQUEST, "Invalid folder name");
        }
        File parentDir = resolveSafeFile(parentRel);
        if (!parentDir.exists() || !parentDir.isDirectory()) {
            return jsonError(Response.Status.NOT_FOUND, "Parent folder not found");
        }
        File newDir = new File(parentDir, folderName);
        String parentPrefix = parentDir.getCanonicalPath() + File.separator;
        if (!newDir.getCanonicalPath().startsWith(parentPrefix)) {
            throw new SecurityException("Folder path escaped parent directory");
        }
        if (newDir.exists()) {
            return jsonError(Response.Status.BAD_REQUEST, "Folder already exists");
        }
        if (!newDir.mkdir()) {
            return jsonError(Response.Status.INTERNAL_ERROR, "Could not create folder");
        }
        JSONObject payload = new JSONObject();
        payload.put("ok", true);
        payload.put("name", newDir.getName());
        return withSecurityHeaders(
                newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8",
                        payload.toString()));
    }

    private File resolveSafeFile(String relativePath) throws IOException {
        if (relativePath == null) {
            return rootDir;
        }
        if (relativePath.indexOf('\0') >= 0) {
            throw new SecurityException("Null byte in path");
        }
        String cleaned = relativePath.replace('\\', '/').trim();
        while (cleaned.startsWith("/")) {
            cleaned = cleaned.substring(1);
        }
        if (cleaned.isEmpty()) {
            return rootDir;
        }
        File candidate = new File(rootDir, cleaned).getCanonicalFile();
        String rootPath = rootDir.getPath();
        String candidatePath = candidate.getPath();
        if (!candidatePath.equals(rootPath) && !candidatePath.startsWith(rootPath + File.separator)) {
            throw new SecurityException("Path traversal blocked");
        }
        return candidate;
    }

    private String toRelativePath(File file) throws IOException {
        String rootPath = rootDir.getPath();
        String filePath = file.getCanonicalPath();
        if (filePath.equals(rootPath)) {
            return "";
        }
        if (filePath.startsWith(rootPath + File.separator)) {
            return filePath.substring(rootPath.length() + 1).replace(File.separatorChar, '/');
        }
        throw new SecurityException("Path outside root");
    }

    private String sanitizeFilename(String raw) {
        if (raw == null) return null;
        String name = raw.replace('\\', '/');
        int lastSlash = name.lastIndexOf('/');
        if (lastSlash >= 0) {
            name = name.substring(lastSlash + 1);
        }
        name = name.replaceAll("[\\p{Cntrl}\"]", "").trim();
        if (name.isEmpty() || ".".equals(name) || "..".equals(name)) {
            return null;
        }
        return name;
    }

    private File uniqueDestinationFile(File dir, String baseName) {
        File candidate = new File(dir, baseName);
        if (!candidate.exists()) return candidate;
        int dot = baseName.lastIndexOf('.');
        String stem = dot > 0 ? baseName.substring(0, dot) : baseName;
        String ext = dot > 0 ? baseName.substring(dot) : "";
        for (int i = 1; i <= 9999; i++) {
            File alt = new File(dir, stem + " (" + i + ")" + ext);
            if (!alt.exists()) return alt;
        }
        return new File(dir, stem + "_" + System.currentTimeMillis() + ext);
    }

    private boolean isAuthenticated(IHTTPSession session) {
        String token = extractSessionToken(session);
        if (token == null) return false;
        Long expiresAt = sessions.get(token);
        if (expiresAt == null) return false;
        if (System.currentTimeMillis() > expiresAt) {
            sessions.remove(token);
            return false;
        }
        return true;
    }

    private String extractSessionToken(IHTTPSession session) {
        String cookieHeader = session.getHeaders().get("cookie");
        if (cookieHeader == null || cookieHeader.isEmpty()) return null;
        String[] parts = cookieHeader.split(";");
        for (String part : parts) {
            String trimmed = part.trim();
            int eq = trimmed.indexOf('=');
            if (eq > 0 && SESSION_COOKIE.equals(trimmed.substring(0, eq).trim())) {
                return trimmed.substring(eq + 1).trim();
            }
        }
        return null;
    }

    private String generateSessionToken() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private String buildCookieHeader(String token, long maxAgeSec, boolean secure) {
        StringBuilder sb = new StringBuilder();
        sb.append(SESSION_COOKIE).append("=").append(token)
                .append("; Path=/; HttpOnly; SameSite=Lax; Max-Age=").append(maxAgeSec);
        if (secure) {
            sb.append("; Secure");
        }
        return sb.toString();
    }

    private boolean isSecureRequest(IHTTPSession session) {
        String proto = firstHeaderValue(session, "x-forwarded-proto");
        if (proto.toLowerCase(Locale.ROOT).startsWith("https")) {
            return true;
        }
        String origin = session.getHeaders().get("origin");
        if (origin != null && origin.toLowerCase(Locale.ROOT).startsWith("https://")) {
            return true;
        }
        String fwdHost = normalizeHost(firstHeaderValue(session, "x-forwarded-host"));
        if (isTunnelHostname(fwdHost)) {
            return true;
        }
        String host = normalizeHost(session.getHeaders().get("host"));
        return isTunnelHostname(host);
    }

    private boolean passesOriginCheck(IHTTPSession session) {
        String customHeader = session.getHeaders().get("x-requested-with");
        if ("PocketCloud".equals(customHeader)) {
            return true;
        }
        String origin = session.getHeaders().get("origin");
        if (origin == null || origin.trim().isEmpty()) {
            return true;
        }
        String originHost = normalizeHost(origin);
        if (originHost.isEmpty()) {
            return false;
        }

        String fwdHost = normalizeHost(firstHeaderValue(session, "x-forwarded-host"));
        if (!fwdHost.isEmpty() && originHost.equals(fwdHost)) {
            return true;
        }

        String host = normalizeHost(session.getHeaders().get("host"));
        if (!host.isEmpty() && originHost.equals(host)) {
            return true;
        }

        String tunnelHost = this.publicTunnelHost;
        if (!tunnelHost.isEmpty() && originHost.equals(tunnelHost)) {
            return true;
        }

        // Standard browser signal guaranteeing request originated from this exact site
        String fetchSite = session.getHeaders().get("sec-fetch-site");
        if ("same-origin".equalsIgnoreCase(fetchSite)) {
            return true;
        }

        return false;
    }

    private static boolean isTunnelHostname(String host) {
        if (host == null || host.isEmpty()) return false;
        return host.endsWith(".trycloudflare.com")
                || host.endsWith(".ngrok-free.app")
                || host.endsWith(".ngrok-free.dev")
                || host.endsWith(".ngrok.app")
                || host.endsWith(".ngrok.io");
    }

    private static String firstHeaderValue(IHTTPSession session, String headerName) {
        String val = session.getHeaders().get(headerName);
        if (val == null || val.trim().isEmpty()) return "";
        int comma = val.indexOf(',');
        return (comma >= 0 ? val.substring(0, comma) : val).trim();
    }

    private static String normalizeHost(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty() || "null".equals(s)) return "";
        s = s.replaceFirst("^https?://", "");
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        int query = s.indexOf('?');
        if (query >= 0) s = s.substring(0, query);
        if (s.endsWith(":443")) {
            s = s.substring(0, s.length() - 4);
        } else if (s.endsWith(":80")) {
            s = s.substring(0, s.length() - 3);
        }
        return s.trim();
    }

    private String getClientIp(IHTTPSession session) {
        String cfIp = firstHeaderValue(session, "cf-connecting-ip");
        if (!cfIp.isEmpty()) {
            return cfIp;
        }
        String xff = firstHeaderValue(session, "x-forwarded-for");
        if (!xff.isEmpty()) {
            return xff;
        }
        String ip = session.getRemoteIpAddress();
        return ip == null ? "unknown" : ip;
    }

    private boolean isRateLimited(String clientKey) {
        long now = System.currentTimeMillis();
        Deque<Long> deque = failedAttempts.get(clientKey);
        if (deque == null) return false;
        synchronized (deque) {
            while (!deque.isEmpty() && now - deque.peekFirst() > RATE_LIMIT_WINDOW_MS) {
                deque.pollFirst();
            }
            return deque.size() >= MAX_LOGIN_ATTEMPTS_PER_WINDOW;
        }
    }

    private void recordFailedAttempt(String clientKey) {
        long now = System.currentTimeMillis();
        Deque<Long> deque = failedAttempts.computeIfAbsent(clientKey, k -> new ArrayDeque<>());
        synchronized (deque) {
            while (!deque.isEmpty() && now - deque.peekFirst() > RATE_LIMIT_WINDOW_MS) {
                deque.pollFirst();
            }
            deque.addLast(now);
        }
    }

    private void cleanupExpiredSessions() {
        long now = System.currentTimeMillis();
        sessions.entrySet().removeIf(entry -> now > entry.getValue());
    }

    private String getQueryParam(IHTTPSession session, String key) {
        String rawQuery = session.getQueryParameterString();
        if (rawQuery == null || rawQuery.isEmpty()) return "";
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = urlDecodePreservePlus(pair.substring(0, eq));
                if (key.equals(k)) {
                    return urlDecodePreservePlus(pair.substring(eq + 1));
                }
            }
        }
        return "";
    }

    @SuppressWarnings("deprecation")
    private String extractFormParam(IHTTPSession session, Map<String, String> files, String key) {
        String val = getFirstParam(session, key);
        if (!val.isEmpty()) {
            return val;
        }
        Map<String, String> legacy = session.getParms();
        if (legacy != null) {
            String legacyVal = legacy.get(key);
            if (legacyVal != null && !legacyVal.isEmpty()) {
                return legacyVal;
            }
        }
        String postData = files == null ? null : files.get("postData");
        if (postData != null && !postData.isEmpty()) {
            for (String pair : postData.split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String k = urlDecodeFormField(pair.substring(0, eq));
                    if (key.equals(k)) {
                        return urlDecodeFormField(pair.substring(eq + 1));
                    }
                }
            }
        }
        return "";
    }

    private String getFirstParam(IHTTPSession session, String key) {
        List<String> values = session.getParameters().get(key);
        return (values != null && !values.isEmpty()) ? values.get(0) : "";
    }

    private static String urlDecodeFormField(String s) {
        try {
            return URLDecoder.decode(s, StandardCharsets.UTF_8.name());
        } catch (Exception e) {
            return s;
        }
    }

    private static String urlDecodePreservePlus(String s) {
        try {
            return URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8.name());
        } catch (Exception e) {
            return s;
        }
    }

    private static String buildContentDisposition(String type, String filename) {
        String fallback = filename.replaceAll("[^A-Za-z0-9._-]", "_");
        String encoded;
        try {
            encoded = URLEncoder.encode(filename, StandardCharsets.UTF_8.name()).replace("+", "%20");
        } catch (Exception e) {
            encoded = fallback;
        }
        return type + "; filename=\"" + fallback + "\"; filename*=UTF-8''" + encoded;
    }

    private static String detectMimeType(String filename) {
        String ext = "";
        int dot = filename.lastIndexOf('.');
        if (dot >= 0 && dot < filename.length() - 1) {
            ext = filename.substring(dot + 1).toLowerCase(Locale.ROOT);
        }
        switch (ext) {
            case "mp4": return "video/mp4";
            case "webm": return "video/webm";
            case "mkv": return "video/x-matroska";
            case "mov": return "video/quicktime";
            case "avi": return "video/x-msvideo";
            case "mp3": return "audio/mpeg";
            case "m4a": return "audio/mp4";
            case "wav": return "audio/wav";
            case "ogg": return "audio/ogg";
            case "flac": return "audio/flac";
            case "jpg":
            case "jpeg": return "image/jpeg";
            case "png": return "image/png";
            case "gif": return "image/gif";
            case "webp": return "image/webp";
            case "bmp": return "image/bmp";
            case "pdf": return "application/pdf";
            case "txt":
            case "log":
            case "md":
            case "csv":
            case "json":
            case "java":
            case "py":
            case "js":
            case "css": return "text/plain; charset=utf-8";
            case "zip": return "application/zip";
            case "apk": return "application/vnd.android.package-archive";
            default:
                String detected = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                return detected != null ? detected : "application/octet-stream";
        }
    }

    private static boolean isActiveHtmlOrSvg(String filename, String mime) {
        String lower = filename.toLowerCase(Locale.ROOT);
        return lower.endsWith(".html") || lower.endsWith(".htm") || lower.endsWith(".svg")
                || lower.endsWith(".xhtml") || lower.endsWith(".xml")
                || mime.contains("html") || mime.contains("svg");
    }

    private static String classifyKind(boolean isDir, String name, String mime) {
        if (isDir) return "folder";
        if (mime.startsWith("image/") && !name.toLowerCase(Locale.ROOT).endsWith(".svg")) return "image";
        if (mime.startsWith("video/")) return "video";
        if (mime.startsWith("audio/")) return "audio";
        if (mime.equals("application/pdf")) return "pdf";
        if (mime.startsWith("text/plain")) return "text";
        return "file";
    }

    private Response redirect(String location) {
        Response res = newFixedLengthResponse(Response.Status.REDIRECT, "text/plain", "");
        res.addHeader("Location", location);
        return withSecurityHeaders(res);
    }

    private Response rangeNotSatisfiable(long totalLength) {
        Response res = newFixedLengthResponse(
                customStatus(416, "Range Not Satisfiable"), "text/plain", "Range Not Satisfiable");
        res.addHeader("Content-Range", "bytes */" + totalLength);
        return withSecurityHeaders(res);
    }

    private Response methodNotAllowed() {
        return plainError(Response.Status.METHOD_NOT_ALLOWED, "Method not allowed");
    }

    private Response plainError(Response.IStatus status, String message) {
        return withSecurityHeaders(
                newFixedLengthResponse(status, "text/plain; charset=utf-8", message));
    }

    private Response jsonError(Response.IStatus status, String message) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("ok", false);
            obj.put("error", message);
        } catch (JSONException ignored) {}
        return withSecurityHeaders(
                newFixedLengthResponse(status, "application/json; charset=utf-8", obj.toString()));
    }

    private Response withSecurityHeaders(Response res) {
        res.addHeader("X-Content-Type-Options", "nosniff");
        res.addHeader("X-Frame-Options", "DENY");
        res.addHeader("Referrer-Policy", "no-referrer");
        res.addHeader("Content-Security-Policy",
                "default-src 'self'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; "
                        + "img-src 'self' data:; media-src 'self'; connect-src 'self'; object-src 'none'; "
                        + "base-uri 'none'; frame-ancestors 'none'");
        return res;
    }

    private static Response.IStatus customStatus(int code, String description) {
        return new Response.IStatus() {
            @Override
            public String getDescription() {
                return code + " " + description;
            }

            @Override
            public int getRequestStatus() {
                return code;
            }
        };
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    private static final class BoundedFileInputStream extends InputStream {
        private final FileInputStream fis;
        private long remaining;

        BoundedFileInputStream(File file, long start, long length) throws IOException {
            this.fis = new FileInputStream(file);
            long skippedTotal = 0;
            while (skippedTotal < start) {
                long s = fis.skip(start - skippedTotal);
                if (s <= 0) {
                    if (fis.read() == -1) break;
                    skippedTotal++;
                } else {
                    skippedTotal += s;
                }
            }
            this.remaining = length;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) return -1;
            int b = fis.read();
            if (b != -1) remaining--;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) return -1;
            int toRead = (int) Math.min(len, remaining);
            int n = fis.read(b, off, toRead);
            if (n > 0) remaining -= n;
            return n;
        }

        @Override
        public void close() throws IOException {
            fis.close();
        }
    }

    private String buildLoginHtml(String errorMessage) {
        String errBlock = errorMessage == null ? ""
                : "<div class=\"err\">" + escapeHtml(errorMessage) + "</div>";
        return "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>PocketCloud · Sign In</title><style>"
                + "*{box-sizing:border-box}body{margin:0;min-height:100vh;display:flex;align-items:center;"
                + "justify-content:center;background:#F4F5F7;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif;padding:20px;color:#111827}"
                + ".card{width:100%;max-width:380px;background:#fff;border:1px solid #E5E7EB;border-radius:20px;padding:32px;box-shadow:0 8px 30px rgba(17,24,39,.05)}"
                + ".logo{width:46px;height:46px;border-radius:14px;background:#EFF6FF;display:flex;align-items:center;justify-content:center;margin-bottom:16px}"
                + "h1{margin:0 0 6px;font-size:22px;font-weight:700}.sub{margin:0 0 22px;color:#6B7280;font-size:14px}"
                + ".err{background:#FEF2F2;border:1px solid #FECACA;color:#991B1B;border-radius:12px;padding:10px 12px;font-size:13px;margin-bottom:16px}"
                + "label{display:block;font-size:13px;font-weight:600;margin-bottom:6px;color:#374151}"
                + "input{width:100%;padding:12px 14px;border:1px solid #D1D5DB;border-radius:12px;font-size:15px;outline:none;transition:border .15s}"
                + "input:focus{border-color:#2563EB;box-shadow:0 0 0 3px rgba(37,99,235,.15)}"
                + "button{width:100%;margin-top:16px;padding:12px;border:0;border-radius:12px;background:#2563EB;color:#fff;font-size:15px;font-weight:600;cursor:pointer}"
                + "button:hover{background:#1D4ED8}"
                + "</style></head><body><form class=\"card\" method=\"post\" action=\"/login\">"
                + "<div class=\"logo\"><svg width=\"24\" height=\"24\" viewBox=\"0 0 24 24\" fill=\"#2563EB\">"
                + "<path d=\"M19.35 10.04C18.67 6.59 15.64 4 12 4 9.11 4 6.6 5.64 5.35 8.04 2.34 8.36 0 10.91 0 14c0 3.31 2.69 6 6 6h13c2.76 0 5-2.24 5-5 0-2.64-2.05-4.78-4.65-4.96z\"/></svg></div>"
                + "<h1>PocketCloud</h1><p class=\"sub\">Enter your server password to access files.</p>"
                + errBlock
                + "<label for=\"pw\">Password</label>"
                + "<input id=\"pw\" name=\"password\" type=\"password\" autocomplete=\"current-password\" required autofocus>"
                + "<button type=\"submit\">Unlock Files</button>"
                + "</form></body></html>";
    }

    private String buildBrowserHtml() {
        return "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>PocketCloud · Files</title><style>"
                + "*{box-sizing:border-box}body{margin:0;background:#F4F5F7;color:#111827;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif}"
                + ".wrap{max-width:1080px;margin:0 auto;padding:20px}"
                + ".top{display:flex;flex-wrap:wrap;gap:12px;align-items:center;justify-content:space-between;margin-bottom:16px}"
                + ".brand{display:flex;align-items:center;gap:10px;font-weight:700;font-size:19px}"
                + ".brand svg{fill:#2563EB}.actions{display:flex;flex-wrap:wrap;gap:8px;align-items:center}"
                + ".btn{border:1px solid #E5E7EB;background:#fff;color:#111827;border-radius:11px;padding:9px 14px;font-size:13px;font-weight:600;cursor:pointer;display:inline-flex;align-items:center;gap:6px}"
                + ".btn:hover{background:#F9FAFB}.btn-p{background:#2563EB;border-color:#2563EB;color:#fff}.btn-p:hover{background:#1D4ED8}"
                + ".card{background:#fff;border:1px solid #E5E7EB;border-radius:18px;overflow:hidden;box-shadow:0 4px 20px rgba(17,24,39,.03)}"
                + ".bar{display:flex;flex-wrap:wrap;gap:10px;align-items:center;justify-content:space-between;padding:14px 16px;border-bottom:1px solid #E5E7EB;background:#FCFCFD}"
                + ".crumbs{display:flex;flex-wrap:wrap;align-items:center;gap:4px;font-size:13px}"
                + ".crumb{border:0;background:transparent;color:#2563EB;font-weight:600;cursor:pointer;padding:4px 6px;border-radius:7px}.crumb:hover{background:#EFF6FF}"
                + ".crumb.cur{color:#111827;cursor:default}.crumb.cur:hover{background:transparent}.sep{color:#9CA3AF}"
                + ".search{padding:8px 12px;border:1px solid #D1D5DB;border-radius:10px;font-size:13px;min-width:210px;outline:none}.search:focus{border-color:#2563EB}"
                + ".drop-hint{display:none;padding:18px;text-align:center;background:#EFF6FF;color:#1D4ED8;font-weight:600;font-size:13px;border-bottom:1px dashed #93C5FD}"
                + ".drop-on .drop-hint{display:block}"
                + ".prog{display:none;padding:10px 16px;border-bottom:1px solid #E5E7EB;background:#F8FAFC;font-size:12px;color:#374151}"
                + ".prog-bar{height:6px;background:#E2E8F0;border-radius:999px;overflow:hidden;margin-top:6px}.prog-fill{height:100%;width:0%;background:#2563EB;transition:width .15s}"
                + "table{width:100%;border-collapse:collapse}th{text-align:left;font-size:11px;text-transform:uppercase;letter-spacing:.04em;color:#6B7280;padding:10px 16px;border-bottom:1px solid #E5E7EB;background:#F9FAFB}"
                + "td{padding:11px 16px;border-bottom:1px solid #F1F5F9;font-size:14px;vertical-align:middle}tr:last-child td{border-bottom:0}"
                + "tbody tr:hover{background:#F9FAFB}.name-cell{display:flex;align-items:center;gap:10px;cursor:pointer;font-weight:500;word-break:break-word}"
                + ".icon{width:30px;height:30px;border-radius:9px;display:inline-flex;align-items:center;justify-content:center;flex-shrink:0;font-size:14px}"
                + ".i-folder{background:#FEF3C7}.i-image{background:#DBEAFE}.i-video{background:#FCE7F3}.i-audio{background:#EDE9FE}.i-file{background:#F3F4F6}"
                + ".muted{color:#6B7280;font-size:13px;white-space:nowrap}.row-acts{display:flex;gap:6px;justify-content:flex-end}"
                + ".empty{padding:44px 16px;text-align:center;color:#6B7280;font-size:14px}"
                + ".modal{display:none;position:fixed;inset:0;background:rgba(15,23,42,.82);z-index:50;align-items:center;justify-content:center;padding:20px}"
                + ".modal.open{display:flex}.modal-box{max-width:960px;width:100%;background:#111827;border-radius:16px;overflow:hidden;box-shadow:0 20px 60px rgba(0,0,0,.45)}"
                + ".modal-hd{display:flex;align-items:center;justify-content:space-between;padding:12px 16px;color:#fff;font-size:14px;border-bottom:1px solid rgba(255,255,255,.12)}"
                + ".modal-bd{display:flex;align-items:center;justify-content:center;max-height:78vh;overflow:auto;background:#000}"
                + ".modal-bd img,.modal-bd video{max-width:100%;max-height:78vh;display:block}.modal-bd audio{width:85%;margin:36px 0}"
                + ".modal-bd pre{width:100%;margin:0;padding:18px;color:#E5E7EB;font-size:13px;white-space:pre-wrap;word-break:break-word;background:#0F172A}"
                + ".mbtn{border:1px solid rgba(255,255,255,.25);background:transparent;color:#fff;border-radius:8px;padding:6px 11px;cursor:pointer;font-size:12px;margin-left:6px}"
                + ".toast{position:fixed;bottom:20px;right:20px;background:#111827;color:#fff;padding:10px 14px;border-radius:10px;font-size:13px;display:none;z-index:80}"
                + "@media(max-width:640px){.hide-sm{display:none}.search{min-width:0;width:100%}}"
                + "</style></head><body><div class=\"wrap\">"
                + "<div class=\"top\"><div class=\"brand\"><svg width=\"24\" height=\"24\" viewBox=\"0 0 24 24\">"
                + "<path d=\"M19.35 10.04C18.67 6.59 15.64 4 12 4 9.11 4 6.6 5.64 5.35 8.04 2.34 8.36 0 10.91 0 14c0 3.31 2.69 6 6 6h13c2.76 0 5-2.24 5-5 0-2.64-2.05-4.78-4.65-4.96z\"/></svg>"
                + "<span>PocketCloud</span></div>"
                + "<div class=\"actions\">"
                + "<button class=\"btn\" id=\"btnNewFolder\" type=\"button\">+ New Folder</button>"
                + "<label class=\"btn btn-p\">Upload Files<input id=\"fileInput\" type=\"file\" multiple hidden></label>"
                + "<form method=\"post\" action=\"/logout\" style=\"margin:0\"><button class=\"btn\" type=\"submit\">Sign Out</button></form>"
                + "</div></div>"
                + "<div class=\"card\" id=\"dropZone\">"
                + "<div class=\"bar\"><div class=\"crumbs\" id=\"crumbs\"></div>"
                + "<input id=\"search\" class=\"search\" placeholder=\"Search this folder…\" type=\"search\"></div>"
                + "<div class=\"drop-hint\">Drop files here to upload to this folder</div>"
                + "<div class=\"prog\" id=\"progWrap\"><div id=\"progLabel\">Uploading…</div><div class=\"prog-bar\"><div class=\"prog-fill\" id=\"progFill\"></div></div></div>"
                + "<table><thead><tr><th>Name</th><th class=\"hide-sm\">Size</th><th class=\"hide-sm\">Modified</th><th style=\"text-align:right\">Actions</th></tr></thead>"
                + "<tbody id=\"list\"></tbody></table>"
                + "<div class=\"empty\" id=\"empty\" style=\"display:none\">This folder is empty.</div>"
                + "</div></div>"
                + "<div class=\"modal\" id=\"modal\"><div class=\"modal-box\">"
                + "<div class=\"modal-hd\"><span id=\"modalTitle\"></span><div>"
                + "<a id=\"modalDownload\" class=\"mbtn\" style=\"text-decoration:none\">Download</a>"
                + "<button id=\"modalClose\" class=\"mbtn\" type=\"button\">Close</button></div></div>"
                + "<div class=\"modal-bd\" id=\"modalBody\"></div></div></div>"
                + "<div class=\"toast\" id=\"toast\"></div>"
                + "<script>"
                + "var curPath='',allItems=[];"
                + "function toast(m){var t=document.getElementById('toast');t.textContent=m;t.style.display='block';clearTimeout(t._h);t._h=setTimeout(function(){t.style.display='none'},2800)}"
                + "function fmtSize(b){if(!b)return'0 B';var u=['B','KB','MB','GB','TB'],i=0;while(b>=1024&&i<u.length-1){b/=1024;i++}return(i?b.toFixed(1):b)+' '+u[i]}"
                + "function fmtDate(ms){var d=new Date(ms);return d.toLocaleDateString()+' '+d.toLocaleTimeString([],{hour:'2-digit',minute:'2-digit'})}"
                + "function iconFor(k){if(k==='folder')return['i-folder','📁'];if(k==='image')return['i-image','🖼'];if(k==='video')return['i-video','🎬'];if(k==='audio')return['i-audio','🎵'];return['i-file','📄']}"
                + "function renderCrumbs(){"
                + "var c=document.getElementById('crumbs');c.textContent='';"
                + "var parts=curPath?curPath.split('/'):[];"
                + "var add=function(lbl,p,isCur){var b=document.createElement('button');b.type='button';b.className='crumb'+(isCur?' cur':'');b.textContent=lbl;if(!isCur)b.onclick=function(){load(p)};c.appendChild(b)};"
                + "add('Internal Storage','',parts.length===0);"
                + "var acc='';parts.forEach(function(seg,idx){var s=document.createElement('span');s.className='sep';s.textContent='›';c.appendChild(s);acc=acc?(acc+'/'+seg):seg;add(seg,acc,idx===parts.length-1)});"
                + "}"
                + "function renderList(){"
                + "var q=document.getElementById('search').value.trim().toLowerCase();"
                + "var tb=document.getElementById('list');tb.textContent='';"
                + "var shown=allItems.filter(function(it){return !q||it.name.toLowerCase().indexOf(q)!==-1});"
                + "document.getElementById('empty').style.display=shown.length?'none':'block';"
                + "shown.forEach(function(it){"
                + "var tr=document.createElement('tr');"
                + "var tdName=document.createElement('td');var box=document.createElement('div');box.className='name-cell';"
                + "var ic=iconFor(it.kind);var badge=document.createElement('span');badge.className='icon '+ic[0];badge.textContent=ic[1];"
                + "var nm=document.createElement('span');nm.textContent=it.name;box.appendChild(badge);box.appendChild(nm);"
                + "box.onclick=function(){if(it.isDir){load(it.path)}else if(it.kind==='image'||it.kind==='video'||it.kind==='audio'||it.kind==='text'){openPreview(it)}else{window.location='/download?path='+encodeURIComponent(it.path)}};"
                + "tdName.appendChild(box);tr.appendChild(tdName);"
                + "var tdSize=document.createElement('td');tdSize.className='muted hide-sm';tdSize.textContent=it.isDir?'Folder':fmtSize(it.size);tr.appendChild(tdSize);"
                + "var tdDate=document.createElement('td');tdDate.className='muted hide-sm';tdDate.textContent=fmtDate(it.modified);tr.appendChild(tdDate);"
                + "var tdAct=document.createElement('td');var acts=document.createElement('div');acts.className='row-acts';"
                + "if(!it.isDir){"
                + "if(it.kind==='image'||it.kind==='video'||it.kind==='audio'||it.kind==='text'){var pv=document.createElement('button');pv.type='button';pv.className='btn';pv.textContent='Preview';pv.onclick=function(){openPreview(it)};acts.appendChild(pv)}"
                + "var dl=document.createElement('a');dl.className='btn';dl.style.textDecoration='none';dl.textContent='Download';dl.href='/download?path='+encodeURIComponent(it.path);acts.appendChild(dl);"
                + "}else{var op=document.createElement('button');op.type='button';op.className='btn';op.textContent='Open';op.onclick=function(){load(it.path)};acts.appendChild(op)}"
                + "tdAct.appendChild(acts);tr.appendChild(tdAct);tb.appendChild(tr);});"
                + "}"
                + "function load(p){"
                + "var em=document.getElementById('empty');var tb=document.getElementById('list');"
                + "if(!allItems.length){em.textContent='Loading files…';em.style.display='block'}"
                + "fetch('/api/files?path='+encodeURIComponent(p||''),{credentials:'same-origin',headers:{'X-Requested-With':'PocketCloud','ngrok-skip-browser-warning':'true'}})"
                + ".then(function(r){"
                + "if(r.status===401){window.location='/login';return null}"
                + "return r.json().catch(function(){throw new Error('Server returned HTTP '+r.status)})"
                + "})"
                + ".then(function(d){"
                + "if(!d)return;"
                + "if(d.error){allItems=[];tb.textContent='';em.textContent=d.error;em.style.display='block';toast(d.error);return}"
                + "em.textContent='This folder is empty.';"
                + "curPath=d.path||'';allItems=d.items||[];renderCrumbs();renderList()"
                + "})"
                + ".catch(function(err){allItems=[];tb.textContent='';var msg=(err&&err.message)?err.message:'Failed to load folder';em.textContent=msg;em.style.display='block';toast(msg)});"
                + "}"
                + "function openPreview(it){"
                + "var mb=document.getElementById('modalBody');mb.textContent='';"
                + "document.getElementById('modalTitle').textContent=it.name;"
                + "document.getElementById('modalDownload').href='/download?path='+encodeURIComponent(it.path);"
                + "var url='/stream?path='+encodeURIComponent(it.path);"
                + "if(it.kind==='image'){var im=document.createElement('img');im.src=url;im.alt=it.name;mb.appendChild(im)}"
                + "else if(it.kind==='video'){var vd=document.createElement('video');vd.src=url;vd.controls=true;vd.autoplay=true;vd.playsInline=true;mb.appendChild(vd)}"
                + "else if(it.kind==='audio'){var au=document.createElement('audio');au.src=url;au.controls=true;au.autoplay=true;mb.appendChild(au)}"
                + "else if(it.kind==='text'){var pr=document.createElement('pre');pr.textContent='Loading…';mb.appendChild(pr);fetch(url).then(function(r){return r.text()}).then(function(t){pr.textContent=t.slice(0,200000)})}"
                + "document.getElementById('modal').classList.add('open');"
                + "}"
                + "function closePreview(){var m=document.getElementById('modal');m.classList.remove('open');document.getElementById('modalBody').textContent=''}"
                + "document.getElementById('modalClose').onclick=closePreview;"
                + "document.getElementById('modal').onclick=function(e){if(e.target===this)closePreview()};"
                + "document.addEventListener('keydown',function(e){if(e.key==='Escape')closePreview()});"
                + "document.getElementById('search').addEventListener('input',renderList);"
                + "function uploadFiles(files){"
                + "if(!files||!files.length)return;"
                + "var pw=document.getElementById('progWrap'),pl=document.getElementById('progLabel'),pf=document.getElementById('progFill');"
                + "pw.style.display='block';var idx=0;"
                + "var next=function(){"
                + "if(idx>=files.length){pw.style.display='none';pf.style.width='0%';toast('Uploaded '+files.length+' file(s)');load(curPath);return}"
                + "var f=files[idx];pl.textContent='Uploading ('+(idx+1)+'/'+files.length+'): '+f.name;pf.style.width='0%';"
                + "var fd=new FormData();fd.append('file',f,f.name);"
                + "var x=new XMLHttpRequest();x.open('POST','/upload?path='+encodeURIComponent(curPath),true);x.setRequestHeader('X-Requested-With','PocketCloud');"
                + "x.upload.onprogress=function(e){if(e.lengthComputable)pf.style.width=Math.round(e.loaded*100/e.total)+'%'};"
                + "x.onload=function(){if(x.status>=200&&x.status<300){idx++;next()}else{pw.style.display='none';toast('Upload failed: '+f.name)}};"
                + "x.onerror=function(){pw.style.display='none';toast('Network error uploading '+f.name)};x.send(fd);};next();}"
                + "document.getElementById('fileInput').addEventListener('change',function(){uploadFiles(this.files);this.value=''});"
                + "var dz=document.getElementById('dropZone');"
                + "dz.addEventListener('dragover',function(e){e.preventDefault();dz.classList.add('drop-on')});"
                + "dz.addEventListener('dragleave',function(){dz.classList.remove('drop-on')});"
                + "dz.addEventListener('drop',function(e){e.preventDefault();dz.classList.remove('drop-on');uploadFiles(e.dataTransfer.files)});"
                + "document.getElementById('btnNewFolder').onclick=function(){"
                + "var n=prompt('New folder name:');if(!n||!n.trim())return;"
                + "fetch('/mkdir?path='+encodeURIComponent(curPath),{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded','X-Requested-With':'PocketCloud'},body:'name='+encodeURIComponent(n.trim())})"
                + ".then(function(r){return r.json()}).then(function(d){if(d.ok){toast('Folder created');load(curPath)}else{toast(d.error||'Failed')}})"
                + ".catch(function(){toast('Failed to create folder')})};"
                + "load('');"
                + "</script></body></html>";
    }
}
