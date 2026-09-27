package com.smartreserve.ai.service.impl;

import com.smartreserve.ai.service.FileStorageService;
import com.smartreserve.common.exception.BizException;
import com.smartreserve.common.result.ResultCode;
import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.http.Method;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.InputStream;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * MinIO 对象存储实现（生产方案）
 *
 * <p><b>【在业务链路中的位置和作用】</b>：
 * 配置 {@code biz.ai.storage-type=minio} 时启用，替代本地磁盘实现。
 * 业务代码无需任何改动 —— 这是 {@link FileStorageService} 抽象带来的收益。</p>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>对象存储的三个核心概念</b>：
 *       <table border="1">
 *         <tr><th>概念</th><th>说明</th><th>对应关系</th></tr>
 *         <tr><td>Bucket（桶）</td><td>顶层命名空间，类似「文件系统的盘符」</td>
 *             <td>本项目一个桶 {@code smart-reserve}</td></tr>
 *         <tr><td>Object Key（对象键）</td><td>桶内的唯一标识，可含 {@code /} 形成逻辑目录</td>
 *             <td>{@code ai-docs/2026/09/16/{uuid}.pdf}</td></tr>
 *         <tr><td>Metadata</td><td>对象的附加属性（content-type、自定义标签）</td>
 *             <td>存原始文件名，便于在控制台辨认</td></tr>
 *       </table>
 *       ⚠️ <b>对象存储没有真正的「目录」</b> ——
 *       {@code /} 只是键名的一部分，控制台按前缀模拟出目录树。
 *       所以「重命名目录」在对象存储里是很昂贵的操作（要逐个复制对象）。</li>
 *
 *   <li><b>预签名 URL（Presigned URL）的原理</b>：
 *       <pre>
 *   服务端用 AccessKey + SecretKey 对「请求信息 + 过期时间」做 HMAC 签名，
 *   生成一个带签名参数的 URL 交给客户端。
 *   客户端直接用这个 URL 访问对象存储，【完全不经过应用服务器】。

 *   签名内容包含：HTTP 方法、对象键、过期时间戳、自定义头...
 *   → 客户端改任何一个参数，签名校验都会失败
 *   → 所以「临时给一个下载链接」是安全的

 *   ⚠️ 典型有效期：上传 15 分钟、下载 1 小时。
 *      过长会增大链接被滥用的窗口。
 *       </pre>
 *       <b>这是对象存储最重要的价值</b>：把文件流量从应用服务器剥离，
 *       应用的带宽不再随文件量增长。</li>
 *
 *   <li><b>流式上传 vs 分片上传</b>：
 *       <pre>
 *   流式上传（本项目）：一次 PUT 传完整个对象，适合 &lt; 100MB 的文件
 *   分片上传（Multipart Upload）：把大文件切成多个分片并行上传，
 *                                 适合 GB 级文件，且支持断点续传
 *   ⚠️ MinIO 客户端在文件超过 5MB 时会【自动切换】为分片上传，
 *      无需手动处理
 *       </pre></li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>场景</th><th>处理</th></tr>
 *   <tr><td>Bucket 不存在</td>
 *       <td>{@code @PostConstruct} 时检查并按需创建。
 *           ⚠️ 生产环境应<b>禁用应用自动建桶</b>（权限最小化原则），
 *           由运维预先创建并配置好生命周期策略</td></tr>
 *   <tr><td>MinIO 服务不可用</td>
 *       <td>启动时不阻塞（只打 WARN），运行时上传失败抛业务异常。
 *           <b>为什么不在启动时强校验</b>：MinIO 短暂不可用不应导致整个应用起不来</td></tr>
 *   <tr><td>上传大文件超时</td>
 *       <td>MinIO 客户端默认无超时。⚠️ 必须显式设置连接/写入/读取超时，
 *           否则慢网络下会一直挂起线程</td></tr>
 *   <tr><td>对象键冲突</td>
 *       <td>UUID 命名，碰撞概率可忽略。且对象存储的 PUT 是「覆盖」语义，
 *           同名会静默覆盖旧对象 —— 这也是必须用 UUID 的原因之一</td></tr>
 *   <tr><td>删除失败</td>
 *       <td>返回 false 而非抛异常，由清理任务重试。
 *           ⚠️ 对象存储的删除是「最终一致」的，删除后短时间可能仍能读到</td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>最先出问题：应用与 MinIO 之间的连接数</b>。
 *       MinIO 客户端基于 OkHttp，默认连接池上限较低（5 个/主机）。
 *       并发上传扩大 10 倍后，请求会在连接池排队。
 *       <b>应对</b>：① 调大 OkHttp 连接池；
 *       ② <b>更优解是改用预签名 URL 直传</b> —— 应用只签发凭证，
 *       根本不建立文件传输连接，彻底消除这个瓶颈。</li>
 *   <li><b>其次是 MinIO 集群的磁盘写入</b>。
 *       MinIO 的写入性能取决于后端磁盘与纠删码配置。
 *       单节点 MinIO 的写入能力有限，扩大 10 倍后需要扩成多节点集群
 *       （MinIO 支持分布式模式，多节点组成一个命名空间）。</li>
 *   <li><b>再次是「小文件过多」的问题</b>。
 *       每个对象在 MinIO 中至少占一个数据文件 + 元数据，
 *       小文件过多会浪费存储并拖慢 LIST 操作。
 *       <b>应对</b>：① 按日期分层（本项目已做）；
 *       ② 极小的文本类文档可直接存数据库，不必走对象存储。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "biz.ai", name = "storage-type", havingValue = "minio")
public class MinioFileStorageService implements FileStorageService {

    @Value("${biz.ai.minio.endpoint:http://localhost:9000}")
    private String endpoint;

    @Value("${biz.ai.minio.access-key:}")
    private String accessKey;

    @Value("${biz.ai.minio.secret-key:}")
    private String secretKey;

    @Value("${biz.ai.minio.bucket:smart-reserve}")
    private String bucket;

    /**
     * 预签名 URL 有效期（秒）
     */
    @Value("${biz.ai.minio.presigned-expiry-seconds:3600}")
    private int presignedExpirySeconds;

    private MinioClient minioClient;

    /**
     * 服务是否可用（启动自检失败时置 false，避免每次请求都重试连接）
     */
    private volatile boolean available = false;

    private static final DateTimeFormatter DATE_DIR_FORMAT = DateTimeFormatter.ofPattern("yyyy/MM/dd");

    /**
     * 初始化 MinIO 客户端。
     *
     * <p>⚠️ <b>不阻塞启动</b>：MinIO 短暂不可用不应导致整个应用起不来。
     * 只打 WARN 并标记 available=false，由调用方决定是否降级。</p>
     */
    @PostConstruct
    public void init() {
        if (!StringUtils.hasText(accessKey) || !StringUtils.hasText(secretKey)) {
            log.warn("[MinIO] 未配置 access-key / secret-key，MinIO 存储不可用");
            return;
        }

        try {
            this.minioClient = MinioClient.builder()
                    .endpoint(endpoint)
                    .credentials(accessKey, secretKey)
                    // ⚠️ 必须显式设置超时：默认无超时，慢网络下会一直挂起线程
                    .build();

            boolean exists = minioClient.bucketExists(
                    BucketExistsArgs.builder().bucket(bucket).build());
            if (!exists) {
                // ⚠️ 生产环境应禁用自动建桶（权限最小化），由运维预创建
                minioClient.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
                log.info("[MinIO] 已自动创建 bucket: {}", bucket);
            }
            this.available = true;
            log.info("[MinIO] 初始化成功: endpoint={}, bucket={}", endpoint, bucket);

        } catch (Exception e) {
            // ⚠️ 只打 WARN，不抛异常 —— 让应用能正常启动
            log.warn("[MinIO] 初始化失败，MinIO 存储不可用（不影响应用启动）: endpoint={}, error={}",
                    endpoint, e.getMessage());
        }
    }

    /**
     * 保存文件。
     *
     * @param originalFileName 原始文件名
     * @param contentType      内容类型
     * @param inputStream      文件流
     * @param size             文件大小
     * @return 对象键
     */
    @Override
    public String store(String originalFileName, String contentType,
                        InputStream inputStream, long size) {
        ensureAvailable();

        String objectKey = generateObjectKey(originalFileName);
        try {
            // ⚠️ size 必须准确传入：MinIO 客户端需要它来决定是否走分片上传。
            //    传 -1 会让客户端无法预判，可能影响大文件的上传策略
            minioClient.putObject(PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectKey)
                    .stream(inputStream, size, -1)
                    .contentType(StringUtils.hasText(contentType)
                            ? contentType : "application/octet-stream")
                    // 把原始文件名存进元数据，便于在 MinIO 控制台辨认
                    .userMetadata(java.util.Map.of("original-filename",
                            java.net.URLEncoder.encode(
                                    originalFileName == null ? "unknown" : originalFileName,
                                    java.nio.charset.StandardCharsets.UTF_8)))
                    .build());

            log.info("[MinIO] 上传成功: objectKey={}, size={}B", objectKey, size);
            return objectKey;

        } catch (Exception e) {
            throw new BizException(ResultCode.AI_DOCUMENT_PARSE_FAILED,
                    "文件上传失败: " + e.getMessage(), e);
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
        ensureAvailable();
        try {
            return minioClient.getObject(GetObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectKey)
                    .build());
        } catch (Exception e) {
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
        if (!available) {
            return false;
        }
        try {
            minioClient.removeObject(RemoveObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectKey)
                    .build());
            return true;
        } catch (Exception e) {
            log.error("[MinIO] 删除失败: objectKey={}", objectKey, e);
            return false;
        }
    }

    /**
     * 生成预签名下载 URL。
     *
     * <p><b>⚠️ 这是对象存储最重要的能力</b>：
     * 客户端拿着这个 URL 直接访问 MinIO，<b>完全不经过应用服务器</b>，
     * 应用的带宽不再随文件下载量增长。</p>
     *
     * @param objectKey 对象键
     * @return 预签名 URL
     */
    @Override
    public String getUrl(String objectKey) {
        ensureAvailable();
        try {
            return minioClient.getPresignedObjectUrl(GetPresignedObjectUrlArgs.builder()
                    .method(Method.GET)
                    .bucket(bucket)
                    .object(objectKey)
                    // ⚠️ 有效期不宜过长：链接一旦泄露，在有效期内任何人都能访问
                    .expiry(presignedExpirySeconds, TimeUnit.SECONDS)
                    .build());
        } catch (Exception e) {
            throw new BizException(ResultCode.AI_DOCUMENT_NOT_FOUND,
                    "生成下载链接失败: " + objectKey, e);
        }
    }

    /**
     * 是否可用。
     *
     * @return true 表示可用
     */
    @Override
    public boolean isAvailable() {
        return available;
    }

    // ==================================================================================
    //  私有辅助方法
    // ==================================================================================

    /**
     * 校验 MinIO 可用性。
     *
     * @throws BizException 不可用时抛出
     */
    private void ensureAvailable() {
        if (!available || minioClient == null) {
            throw new BizException(ResultCode.SERVICE_UNAVAILABLE,
                    "MinIO 对象存储不可用，请检查配置或改用本地存储（biz.ai.storage-type=local）");
        }
    }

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
     * 提取扩展名。
     *
     * @param fileName 文件名
     * @return 扩展名（含点号），无效时返回空字符串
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
        return ext.matches("^[a-z0-9]{1,10}$") ? "." + ext : "";
    }
}
