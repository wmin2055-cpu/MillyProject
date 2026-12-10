package com.mailops.demo.api;

import com.mailops.demo.auth.RequirePermission;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 邮件素材（图片）上传与读取。
 *
 * 为什么要有这个接口：图文模块此前只能填"图注 / 链接 / 按钮文案"，没有放图的地方，
 * 后端渲染器直接输出"素材占位"方块 —— 运营根本无法在邮件里放图。
 *
 * 设计取舍：
 * 1. **落磁盘不落库**。图片是二进制、体积大，放 bytea 会把库撑爆且备份变慢；
 *    放磁盘目录后用静态 URL 直出，邮件客户端取图也走这条路。
 * 2. **文件名不可猜**。存的是 `yyyyMMdd/<32位随机>.<ext>`，不用原文件名，
 *    防遍历、防同名覆盖、也不把用户原始文件名（可能含隐私）暴露在 URL 上。
 * 3. **白名单校验**。按文件头魔数判断真实类型，不信 Content-Type 与扩展名；
 *    SVG 一律拒绝（SVG 可内嵌脚本，邮件里没法沙箱化）。
 * 4. **读取走匿名**（见 SecurityConfig）：邮件客户端打开图片时没有登录态，
 *    素材 URL 必须匿名可达，否则收件人看到的是裂图。URL 本身含 32 位随机串，
 *    等价于不可枚举的签名。
 */
@RestController
@RequestMapping("/api")
public class AssetController {

    /** 允许的图片类型：魔数前缀 → 扩展名与 Content-Type */
    private static final Map<String, String[]> TYPES = Map.of(
            "image/png",  new String[]{"89504e47", "png"},
            "image/jpeg", new String[]{"ffd8ff", "jpg"},
            "image/gif",  new String[]{"47494638", "gif"},
            "image/webp", new String[]{"52494646", "webp"}
    );

    private static final long MAX_BYTES = 5L * 1024 * 1024;   // 单张 5MB

    @Value("${mail.asset.dir:/opt/mailops/assets}")
    private String assetDir;

    /**
     * 上传图片，返回可直接填进图文模块的 URL。
     * 需要 template:write —— 只有能编辑模板的角色才需要传图。
     */
    @PostMapping(value = "/assets", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @RequirePermission({"template:write"})
    public Map<String, Object> upload(@RequestParam("file") MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            throw com.mailops.demo.service.ApiException.invalid(java.util.List.of("请选择要上传的图片"));
        }
        if (file.getSize() > MAX_BYTES) {
            throw com.mailops.demo.service.ApiException.invalid(java.util.List.of(
                    "图片超过 5MB 上限（当前 " + (file.getSize() / 1024 / 1024) + "MB）"));
        }

        byte[] bytes = file.getBytes();
        String sniffed = sniff(bytes);
        if (sniffed == null) {
            // 明确拒绝 SVG 与其它类型，并说明原因
            String orig = file.getOriginalFilename() == null ? "" : file.getOriginalFilename().toLowerCase(Locale.ROOT);
            String hint = orig.endsWith(".svg")
                    ? "SVG 不支持：SVG 可内嵌脚本，邮件客户端无法沙箱化，请导出为 PNG/JPG 后再上传"
                    : "不支持的图片格式，仅支持 PNG / JPG / GIF / WebP";
            throw com.mailops.demo.service.ApiException.invalid(java.util.List.of(hint));
        }

        String ext = TYPES.get(sniffed)[1];
        String day = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"));
        String name = UUID.randomUUID().toString().replace("-", "") + "." + ext;

        Path dir = Paths.get(assetDir, day);
        Files.createDirectories(dir);
        Path target = dir.resolve(name);
        Files.write(target, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);

        Map<String, Object> r = new LinkedHashMap<>();
        // 相对路径：跟着部署域名走，换域名不用改已存的模板
        r.put("url", "/api/assets/" + day + "/" + name);
        r.put("contentType", sniffed);
        r.put("size", bytes.length);
        r.put("width", 0);      // 前端按需自己读 naturalWidth，后端不解码图片
        return r;
    }

    /** 读取图片：匿名可达（邮件客户端没有登录态） */
    @GetMapping("/assets/{day}/{name}")
    public ResponseEntity<byte[]> get(@PathVariable String day, @PathVariable String name) {
        // 路径参数白名单校验：防 ../ 穿越与任意文件读取
        if (!day.matches("\\d{8}") || !name.matches("[0-9a-f]{32}\\.(png|jpg|gif|webp)")) {
            return ResponseEntity.notFound().build();
        }
        Path p = Paths.get(assetDir, day, name).normalize();
        // 再校验一次归一后的路径确实落在素材目录内（双保险）
        if (!p.startsWith(Paths.get(assetDir).normalize()) || !Files.isRegularFile(p)) {
            return ResponseEntity.notFound().build();
        }
        try {
            byte[] data = Files.readAllBytes(p);
            String ct = name.endsWith(".png") ? "image/png"
                    : name.endsWith(".gif") ? "image/gif"
                    : name.endsWith(".webp") ? "image/webp" : "image/jpeg";
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType(ct))
                    // 文件名含随机串，内容永不变化 → 可长期缓存
                    .header("Cache-Control", "public, max-age=31536000, immutable")
                    .header("X-Content-Type-Options", "nosniff")
                    .body(data);
        } catch (IOException e) {
            return ResponseEntity.notFound().build();
        }
    }

    /**
     * 按文件头魔数判断真实类型，不信 Content-Type / 扩展名。
     * 返回 Content-Type 或 null（不支持）。
     */
    private static String sniff(byte[] b) {
        if (b == null || b.length < 12) return null;
        String head = hex(b, 4);   // 前 4 字节
        for (Map.Entry<String, String[]> e : TYPES.entrySet()) {
            String prefix = e.getValue()[0];
            if (head.startsWith(prefix)) {
                // WebP 需要额外校验 RIFF....WEBP
                if ("image/webp".equals(e.getKey())) {
                    if (b.length < 12 || !"WEBP".equals(new String(b, 8, 4, java.nio.charset.StandardCharsets.US_ASCII))) {
                        continue;
                    }
                }
                return e.getKey();
            }
        }
        return null;
    }

    private static String hex(byte[] b, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(n, b.length); i++) {
            sb.append(String.format("%02x", b[i]));
        }
        return sb.toString();
    }
}
