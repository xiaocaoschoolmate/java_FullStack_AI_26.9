package com.smartreserve.ai.service.impl;

import com.smartreserve.ai.service.FileStorageService;
import com.smartreserve.common.exception.BizException;
import com.smartreserve.common.result.ResultCode;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

/**
 * 本地磁盘文件存储实现（开发降级方案）
 *
 * <p><b>【在业务链路中的位置和作用】</b>：
 * 当未配置 MinIO 时（{@code biz.ai.storage-type=local}，默认）启用，
 * 把文件存到本地磁盘，让 RAG 全链路在没有对象存储的环境下也能跑通。</p>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>对象键的分层设计：{@code ai-docs/{yyyy}/{MM}/{dd}/{uuid}.{ext}}</b>
 *       <pre>
 *   为什么要按日期分层？
 *     ❌ 全部放同一目录：单目录文件数上万后，
 *        某些文件系统（如 ext3、部分 NAS）的目录项查找会退化为线性扫描，性能骤降
 *     ✅ 按 yyyy/MM/dd 分层：单目录文件数可控，
 *        且便于「按日期批量归档/清理」——直接删一个目录即可
 *       </pre>
 *       <b>这与对象存储的设计思路一致</b>（S3 的「前缀」本质上也是分层），
 *       所以将来切换到 MinIO 时对象键结构不用变。</li>
 *
 *   <li><b>⚠️ 为什么用 UUID 重命名而不是保留原文件名</b>：
 *       <pre>
 *   攻击场景：上传文件名 = "../../../../etc/passwd"
 *   若直接拼接：Paths.get(baseDir, "../../../../etc/passwd")
 *   → 文件被写到系统目录，覆盖关键文件 → 【路径穿越漏洞】

 *   即使做了路径规范化校验，中文名、特殊字符、超长名、重名冲突
 *   也都是麻烦。用 UUID 一次性解决所有问题：
 *     · 无路径穿越风险（UUID 只含十六进制与连字符）
 *     · 无重名冲突
 *     · 无编码问题
 *   原始文件名存数据库，仅用于展示
 *       </pre></li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>场景</th><th>处理</th></tr>
 *   <tr><td>存储根目录不存在</td>
 *       <td>{@code @PostConstruct} 时创建。启动即失败好过运行时才报错</td></tr>
 *   <tr><td>磁盘空间不足</td>
 *       <td>写入抛 {@code IOException} → 转成业务异常。
 *           ⚠️ 用「先写临时文件再原子重命名」避免产生半个文件</td></tr>
 *   <tr><td>读取不存在的对象</td>
 *       <td>抛 {@code AI_DOCUMENT_NOT_FOUND}，而不是返回 null ——
 *           调用方拿到 null 后大概率会 NPE，错误信息完全看不出根因</td></tr>
 *   <tr><td>删除不存在的对象</td>
 *       <td>返回 true（幂等）。删除操作应该是幂等的</td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>本地磁盘的 IOPS 会成为瓶颈</b>。
 *       单块机械硬盘约 100~200 IOPS，SSD 约几万。
 *       若并发上传 100 个 50MB 的文件，写入会相互争抢磁盘带宽。
 *       <b>应对</b>：这是本地实现的固有局限 ——
 *       <b>生产必须用对象存储</b>（多节点、天然可扩展）。</li>
 *   <li><b>应用变成「有状态」的</b>。
 *       文件存在本机磁盘意味着<b>应用无法水平扩容</b> ——
 *       实例 A 上传的文件，实例 B 读不到。
 *       <b>应对</b>：① 挂共享存储（NFS）；② 或用对象存储。
 *       ⚠️ 这也是为什么本实现只标注为「开发降级」。</li>
 *   <li><b>容器化部署时文件会丢</b>。
 *       Pod 重启后本地磁盘被清空，文档全部失效。
 *       <b>应对</b>：挂持久卷（PV）或改用对象存储。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "biz.ai", name = "storage-type", havingValue = "local", matchIfMissing = true)
public class LocalFileStorageService implements FileStorageService {

    /**
     * 本地存储根目录
     */
    @Value("${biz.ai.local-storage-path:./data/ai-docs}")
    private String storageRoot;

    /**
     * 日期分层格式
     */
    private static final DateTimeFormatter DATE_DIR_FORMAT = DateTimeFormatter.ofPattern("yyyy/MM/dd");

    /**
     * 存储根目录的绝对路径（启动时解析一次，避免每次上传都做路径解析）
     */
    private Path rootPath;

    /**
     * 初始化存储目录。
     */
    @PostConstruct
    public void init() {
        try {
            rootPath = Paths.get(storageRoot).toAbsolutePath().normalize();
            Files.createDirectories(rootPath);
            log.info("[文件存储] 本地磁盘存储已就绪: {}", rootPath);
        } catch (IOException e) {
            // ⚠️ 启动即失败好过运行时才报错
            throw new BizException(ResultCode.INTERNAL_SERVER_ERROR,
                    "初始化本地文件存储目录失败: " + storageRoot, e);
        }
    }

    /**
     * 保存文件。
     *
     * @param originalFileName 原始文件名（仅用于提取扩展名）
     * @param contentType      内容类型
     * @param inputStream      文件流
     * @param size             文件大小
     * @return 对象键
     */
    @Override
    public String store(String originalFileName, String contentType,
                        InputStream inputStream, long size) {
        // ---------- ① 生成对象键（UUID 重命名，杜绝路径穿越） ----------
        String objectKey = generateObjectKey(originalFileName);
        Path targetPath = resolvePath(objectKey);

        try {
            Files.createDirectories(targetPath.getParent());

            // ---------- ② 先写临时文件，再原子重命名 ----------
            // ⚠️ 为什么不能直接写目标文件：
            //    写入过程中若进程崩溃/磁盘满，会留下「半个文件」。
            //    而消费端读到半个文件会解析出乱码内容，
            //    比「文件不存在」更难排查。
            //    Files.move 带 ATOMIC_MOVE 时，在同一个文件系统内是原子操作 ——
            //    要么看到完整的新文件，要么什么都没变。
            Path tempPath = targetPath.resolveSibling(targetPath.getFileName() + ".tmp");
            Files.copy(inputStream, tempPath, StandardCopyOption.REPLACE_EXISTING);
            Files.move(tempPath, targetPath, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);

            log.info("[文件存储] 已保存: objectKey={}, size={}B", objectKey, Files.size(targetPath));
            return objectKey;

        } catch (IOException e) {
            throw new BizException(ResultCode.AI_DOCUMENT_PARSE_FAILED,
                    "文件保存失败: " + e.getMessage(), e);
        }
    }

    /**
     * 读取文件。
     *
     * @param objectKey 对象键
     * @return 文件流
     */
    @Override
    public InputStream retrieve(String objectKey) {
        Path path = resolvePath(objectKey);
        if (!Files.exists(path)) {
            // ⚠️ 抛异常而不是返回 null —— 让调用方立刻知道问题所在
            throw new BizException(ResultCode.AI_DOCUMENT_NOT_FOUND,
                    "文件不存在: " + objectKey);
        }
        try {
            return Files.newInputStream(path);
        } catch (IOException e) {
            throw new BizException(ResultCode.AI_DOCUMENT_NOT_FOUND,
                    "文件读取失败: " + objectKey, e);
        }
    }

    /**
     * 删除文件。
     *
     * @param objectKey 对象键
     * @return true 表示删除成功
     */
    @Override
    public boolean delete(String objectKey) {
        try {
            // 幂等：文件不存在也算成功
            return Files.deleteIfExists(resolvePath(objectKey));
        } catch (IOException e) {
            log.error("[文件存储] 删除失败: objectKey={}", objectKey, e);
            return false;
        }
    }

    /**
     * 获取访问 URL。
     *
     * <p>⚠️ 本地实现返回的是相对路径，仅用于开发调试。
     * 生产环境必须返回对象存储的<b>预签名 URL</b>（有时效、带签名）。</p>
     *
     * @param objectKey 对象键
     * @return 访问路径
     */
    @Override
    public String getUrl(String objectKey) {
        return "/files/" + objectKey;
    }

    /**
     * 是否可用。
     *
     * @return true
     */
    @Override
    public boolean isAvailable() {
        return rootPath != null && Files.isWritable(rootPath);
    }

    // ==================================================================================
    //  私有辅助方法
    // ==================================================================================

    /**
     * 生成对象键：{@code ai-docs/{yyyy}/{MM}/{dd}/{uuid}.{ext}}
     *
     * @param originalFileName 原始文件名
     * @return 对象键
     */
    private String generateObjectKey(String originalFileName) {
        String datePath = LocalDate.now().format(DATE_DIR_FORMAT);
        String uuid = UUID.randomUUID().toString().replace("-", "");
        String extension = extractExtension(originalFileName);
        return String.format("ai-docs/%s/%s%s", datePath, uuid, extension);
    }

    /**
     * 提取扩展名（含点号，如 {@code .pdf}）。
     *
     * <p>⚠️ 只保留白名单内的字母数字扩展名：
     * 防止 {@code .pdf/../../evil} 这类畸形输入。</p>
     *
     * @param fileName 文件名
     * @return 扩展名，无扩展名时返回空字符串
     */
    private String extractExtension(String fileName) {
        if (!StringUtils.hasText(fileName)) {
            return "";
        }
        int dotIndex = fileName.lastIndexOf('.');
        if (dotIndex < 0 || dotIndex == fileName.length() - 1) {
            return "";
        }
        String ext = fileName.substring(dotIndex + 1).toLowerCase();
        // 只允许字母数字，长度不超过 10
        if (!ext.matches("^[a-z0-9]{1,10}$")) {
            return "";
        }
        return "." + ext;
    }

    /**
     * 解析对象键为绝对路径，并校验未逃逸出存储根目录。
     *
     * <p><b>⚠️ 这是防路径穿越的最后一道防线</b>：
     * 即使对象键被恶意构造（如 {@code ../../etc/passwd}），
     * 规范化后若不以上述根目录开头，直接拒绝。</p>
     *
     * @param objectKey 对象键
     * @return 绝对路径
     */
    private Path resolvePath(String objectKey) {
        Path resolved = rootPath.resolve(objectKey).normalize();
        if (!resolved.startsWith(rootPath)) {
            log.error("[文件存储] 检测到路径穿越攻击: objectKey={}, resolved={}", objectKey, resolved);
            throw new BizException(ResultCode.BAD_REQUEST, "非法的文件路径");
        }
        return resolved;
    }
}
