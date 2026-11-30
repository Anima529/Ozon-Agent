package com.ozonagent.product.service;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;

/** 下载采集器使用的公开图片 CDN 资源。 */
@Component
public class SkuImageDownloader {
    private static final int MAX_BYTES = 16 * 1024 * 1024;

    /**
     * 从受支持的 CDN 下载单张原图，限制响应大小和读取等待时间。
     *
     * @param address 选定 SKU 的规格图地址
     * @return 图片原始字节
     * @throws IOException 来源无效或上游未返回可用数据
     */
    public byte[] download(String address) throws IOException {
        URI uri = URI.create(address);
        String host = uri.getHost();
        if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null
                || !host.toLowerCase(java.util.Locale.ROOT).endsWith(".alicdn.com")
                || uri.getRawUserInfo() != null || (uri.getPort() != -1 && uri.getPort() != 443)) {
            throw new IOException("素材来源须为阿里 CDN 的 HTTPS 图片地址。");
        }
        HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(15000);
        try {
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                throw new IOException("图片服务返回 HTTP " + connection.getResponseCode());
            }
            try (InputStream input = connection.getInputStream()) {
                byte[] bytes = input.readNBytes(MAX_BYTES + 1);
                if (bytes.length > MAX_BYTES) {
                    throw new IOException("单张规格图超过 16 MiB。");
                }
                return bytes;
            }
        } finally {
            connection.disconnect();
        }
    }
}
