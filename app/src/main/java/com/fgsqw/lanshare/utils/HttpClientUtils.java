package com.fgsqw.lanshare.utils;


import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * @author fgsq
 * @comments http请求工具类
 * @date 2024/4/28 16:03
 */
public class HttpClientUtils {

    private final static String END_FLAG = "\r\n";

    /**
     * @return String
     * @author fgsq
     * @comments 发送POST请求
     * @date 2024/4/28 16:01
     */
    public static String sendPostRequest(String urlString, String payload) {
        try {
            URL url = new URL(urlString);
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setDoOutput(true);
            try (OutputStream outputStream = connection.getOutputStream()) {
                byte[] input = payload.getBytes(FileUtil.UTF_8);
                outputStream.write(input, 0, input.length);
            }
            BufferedReader reader = new BufferedReader(new InputStreamReader(connection.getInputStream()));
            StringBuilder response = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                response.append(line);
            }
            reader.close();
            connection.disconnect();
            return response.toString();
        } catch (IOException e) {
            LLog.error(e);
        }
        return null;
    }

    /**
     * @return String
     * @author fgsq
     * @comments 上传文件
     * @date 2024/4/28 16:00
     */
    public static String uploadFiles(String urlString, File[] files) {
        try {
            String boundary = StringUtils.getUUID();
            URL url = new URL(urlString);
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=---" + boundary);
            // 允许输出
            connection.setDoOutput(true);
            // 用于写入数据
            OutputStream os = connection.getOutputStream();
            for (int i = 0; i < files.length; i++) {
                File file = files[i];
                String sb = "-----" + boundary + END_FLAG +
                        "Content-Disposition: form-data; name=\"file\";filename=\"" +
                        file.getName() + "\""
                        + END_FLAG
                        + "Content-Type: " + HttpURLConnection.guessContentTypeFromName(file.getName())
                        + END_FLAG
                        + END_FLAG;
                // 添加文件
                os.write(sb.getBytes(FileUtil.UTF_8));
                FileInputStream fis = new FileInputStream(file);
                // 写入文件
                IOUtil.transfer(fis, os);
                os.flush();
                fis.close();
                // 发送结束标记
                os.write(END_FLAG.getBytes(FileUtil.UTF_8));
                os.write(("-----" + boundary).getBytes(FileUtil.UTF_8));
                if (i == files.length - 1) {
                    os.write(("--").getBytes(FileUtil.UTF_8));
                }
                os.write(END_FLAG.getBytes(FileUtil.UTF_8));
                os.flush();
            }
            // 读取响应内容
            BufferedReader in = new BufferedReader(new InputStreamReader(connection.getInputStream()));
            String inputLine;
            StringBuilder response = new StringBuilder();
            while ((inputLine = in.readLine()) != null) {
                response.append(inputLine);
            }
            in.close();
            connection.disconnect();
            return response.toString();
        } catch (IOException e) {
            LLog.error(e);
        }
        return "";
    }

    /**
     * 带状态码、带超时的 GET。原来那个只认 2xx、出错一律返回 null 还不设超时，
     * 更新检查这里必须区分"网络不通"和"GitHub 限流 403"，否则只能写"检查失败"这种废话。
     */
    public static Response get(String urlString, Map<String, String> headers,
                              int connectMs, int readMs) {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(urlString);
            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(connectMs);
            connection.setReadTimeout(readMs);
            connection.setInstanceFollowRedirects(true);
            if (headers != null) {
                for (Map.Entry<String, String> entry : headers.entrySet()) {
                    connection.setRequestProperty(entry.getKey(), entry.getValue());
                }
            }
            int code = connection.getResponseCode();
            // 非 2xx 时正文在 errorStream 里，GitHub 的限流原因就写在那儿，不读等于不知道
            InputStream raw = code >= 400 ? connection.getErrorStream() : connection.getInputStream();
            return new Response(code, readAll(raw));
        } catch (IOException e) {
            LLog.error(e);
            return new Response(-1, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static String readAll(InputStream stream) throws IOException {
        if (stream == null) {
            return "";
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int read;
        while ((read = stream.read(chunk)) != -1) {
            buffer.write(chunk, 0, read);
        }
        stream.close();
        return new String(buffer.toByteArray(), FileUtil.UTF_8);
    }

    /**
     * 可取消、能报失败的下载。旧 {@link #downloadFile} 把异常吞进日志且不回调，
     * 用在更新上就是"进度条永远转圈"，所以下载 APK 一律走这条。
     *
     * @param cancel 外部置 true 即中断，并回调"已取消"
     */
    public static void download(String fileUrl, String saveFilePath, Map<String, String> headers,
                                java.util.concurrent.atomic.AtomicBoolean cancel,
                                DownloadListener listener) {
        HttpURLConnection connection = null;
        File target = new File(saveFilePath);
        try {
            URL url = new URL(fileUrl);
            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(15000);
            // 分包之间允许更长的静默：GitHub 的 CDN 偶发几十秒不出数据，太短会把好下载掐死
            connection.setReadTimeout(30000);
            connection.setInstanceFollowRedirects(true);
            if (headers != null) {
                for (Map.Entry<String, String> entry : headers.entrySet()) {
                    connection.setRequestProperty(entry.getKey(), entry.getValue());
                }
            }
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                fail(listener, target, "HTTP " + code);
                return;
            }
            long total = contentLength(connection);
            if (listener != null) {
                listener.onLength(total);
            }
            long done = 0;
            long lastReport = 0;
            byte[] buffer = new byte[16384];
            try (InputStream inputStream = connection.getInputStream();
                 FileOutputStream outputStream = new FileOutputStream(target)) {
                int read;
                while ((read = inputStream.read(buffer)) != -1) {
                    if (cancel != null && cancel.get()) {
                        throw new IOException("cancelled");
                    }
                    outputStream.write(buffer, 0, read);
                    done += read;
                    long now = System.currentTimeMillis();
                    if (listener != null && (now - lastReport >= 120 || (total > 0 && done == total))) {
                        lastReport = now;
                        listener.onProgress(done, total);
                    }
                }
            }
            if (total > 0 && done < total) {
                fail(listener, target, "incomplete");
                return;
            }
            if (listener != null) {
                listener.onSuccess(saveFilePath, done);
            }
        } catch (IOException e) {
            LLog.error(e);
            fail(listener, target, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    /** Content-Length 要走 header 取 long：getContentLength 是 int，且这里只用它算百分比 */
    private static long contentLength(HttpURLConnection connection) {
        String value = connection.getHeaderField("Content-Length");
        if (value == null) {
            return -1;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static void fail(DownloadListener listener, File target, String message) {
        // 半截包留着只会让下一次"断点"装出坏 APK，直接删掉
        if (target.exists() && !target.delete()) {
            target.deleteOnExit();
        }
        if (listener != null) {
            listener.onFail(message);
        }
    }

    public interface DownloadListener {
        void onLength(long total);

        void onProgress(long done, long total);

        void onSuccess(String path, long total);

        void onFail(String message);
    }

    /** 状态码 + 正文；{@code code==-1} 表示压根没连上，body 里是异常信息 */
    public static final class Response {
        public final int code;
        public final String body;

        Response(int code, String body) {
            this.code = code;
            this.body = body == null ? "" : body;
        }

        public boolean ok() {
            return code >= 200 && code < 300;
        }
    }
}
