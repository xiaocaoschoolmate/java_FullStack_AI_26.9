package com.smartreserve.ai.service;

import java.io.InputStream;

/**
 * 文件存储服务
 *
 * <p><b>【在业务链路中的位置和作用】</b></p>
 * <pre>
 *   【本服务】文档上传接口
 *     ├─ 保存原始文件（MinIO / 本地磁盘）
 *     ├─ 返回可访问的 URL / 对象键
 *     └─ 落库 t_ai_document（status=0 待处理）
 *              ↓
 *   发 MQ 消息 → 异步解析消费者读取文件 → Tika 提取文本
 * </pre>
 * <p><b>为什么原始文件必须持久化</b>：解析失败时要能重新解析（如换用更好的
 * 分块策略、或 Tika 升级后支持了某种格式）。若只存解析后的文本，
 * 这些「重放」能力就永久丢失了。</p>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>为什么用对象存储而不是数据库 BLOB</b>：
 *       <table border="1">
 *         <tr><th>维度</th><th>DB BLOB</th><th>对象存储（MinIO/S3/OSS）</th></tr>
 *         <tr><td>容量成本</td><td>高（数据库存储最贵）</td><td>低</td></tr>
 *         <tr><td>对 DB 的影响</td><td>❌ 大字段撑大表空间、拖慢备份、占用 buffer pool</td>
 *             <td>✅ DB 只存「对象键」（几百字节）</td></tr>
 *         <tr><td>访问方式</td><td>必须经过应用层</td>
 *             <td>✅ 可生成预签名 URL 让前端直传/直读，<b>不占用应用带宽</b></td></tr>
 *         <tr><td>水平扩展</td><td>难</td><td>✅ 天然支持</td></tr>
 *       </table>
 *       <b>结论</b>：文件与结构化数据必须分开存储，这是架构上的基本分工。</li>
 *
 *   <li><b>为什么用「接口 + 多实现」而不是直接用 MinIO SDK</b>：
 *       <pre>
 *   本项目提供两个实现，通过配置切换：
 *     · MinioFileStorageService  —— 生产方案（需 MinIO 服务）
 *     · LocalFileStorageService  —— 本地开发降级（存磁盘）

 *   价值：① 本地无 MinIO 时项目仍能跑通全链路；
 *        ② 未来换阿里云 OSS / 腾讯云 COS 只需新增一个实现类，业务代码零改动；
 *        ③ 单元测试时可用内存实现（Map&lt;String, byte[]&gt;）避免真实 IO。
 *       </pre>
 *       <b>这是「依赖倒置原则」的直接收益</b>：业务代码依赖抽象，不依赖具体存储厂商。</li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>边界场景</th><th>处理方式</th></tr>
 *   <tr><td>文件名含路径穿越字符（{@code ../../etc/passwd}）</td>
 *       <td>⚠️ <b>绝不使用原始文件名作为存储路径</b>。
 *           用「UUID + 原扩展名」重新命名，原始文件名只存在数据库里供展示。
 *           这是文件上传最经典的安全漏洞</td></tr>
 *   <tr><td>文件类型伪造（把 .exe 改名成 .pdf）</td>
 *       <td>校验<b>文件魔数</b>（前几个字节）而非扩展名；
 *           本项目简化为扩展名白名单 + Tika 解析失败即拒绝</td></tr>
 *   <tr><td>上传中断（网络抖动）</td>
 *       <td>对象存储的 PUT 是原子的 —— 要么完整写入、要么不存在，
 *           不会产生「半个文件」。这是相比直接写本地磁盘的优势</td></tr>
 *   <tr><td>存储空间耗尽</td>
 *       <td>写入失败 → 抛异常 → 事务回滚 → 文档记录不落库。
 *           <b>顺序很重要：先存文件再落库</b>，否则会产生「有记录无文件」的脏数据</td></tr>
 *   <tr><td>删除文档</td>
 *       <td>⚠️ 对象存储的删除有延迟且可能失败。
 *           应采用「先标记 DB 删除，再由清理任务删对象」的最终一致策略，
 *           而不是「DB 与对象存储同时删」</td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>最先出问题：应用的上传带宽</b>。
 *       若走「前端 → 应用 → MinIO」的中转模式，
 *       所有文件流量都会经过应用服务器。
 *       上传量扩大 10 倍后，<b>应用带宽先于 CPU 成为瓶颈</b>。
 *       <b>应对</b>：改用<b>预签名 URL 直传</b> ——
 *       应用只负责「签发一个有时效的上传凭证」，前端拿着凭证直接传 MinIO，
 *       应用完全不碰文件字节流。这是对象存储最核心的价值之一。</li>
 *   <li><b>其次是应用的临时磁盘</b>。
 *       若用「先落本地临时文件，再上传」的模式，
 *       并发上传会迅速吃满临时磁盘空间。
 *       <b>应对</b>：用流式上传（{@code InputStream} 直接透传），不落临时文件。</li>
 *   <li><b>再次是文件名的唯一性</b>。
 *       若用「时间戳 + 随机数」命名，高并发下碰撞概率上升。
 *       <b>应对</b>：用 UUID（碰撞概率可忽略）或雪花 ID。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public interface FileStorageService {

    /**
     * 保存文件。
     *
     * @param originalFileName 原始文件名（仅用于提取扩展名，<b>绝不用于路径拼接</b>）
     * @param contentType      内容类型
     * @param inputStream      文件流
     * @param size             文件大小（字节）
     * @return 对象键（用于后续读取与删除）
     */
    String store(String originalFileName, String contentType, InputStream inputStream, long size);

    /**
     * 读取文件。
     *
     * @param objectKey 对象键
     * @return 文件流（调用方负责关闭）
     */
    InputStream retrieve(String objectKey);

    /**
     * 删除文件。
     *
     * @param objectKey 对象键
     * @return true 表示删除成功
     */
    boolean delete(String objectKey);

    /**
     * 获取可访问的 URL（用于前端下载）。
     *
     * <p>⚠️ 生产环境应返回<b>预签名 URL</b>（有时效、带签名），
     * 而不是公开 URL —— 否则任何人都能通过猜测路径下载内部文档。</p>
     *
     * @param objectKey 对象键
     * @return 可访问 URL
     */
    String getUrl(String objectKey);

    /**
     * 当前实现是否可用（用于启动自检与降级判断）。
     *
     * @return true 表示可用
     */
    boolean isAvailable();
}
