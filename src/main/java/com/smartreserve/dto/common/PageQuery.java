package com.smartreserve.dto.common;

import com.smartreserve.common.constant.BizConstants;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/**
 * 分页查询基类 DTO
 *
 * <p><b>职责</b>：承载分页参数，供所有列表查询 DTO 继承。</p>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>DTO 与 Entity 的区别（必须分清）</b>：
 *       <table border="1">
 *         <tr><th>类型</th><th>作用</th><th>面向谁</th><th>能否含校验注解</th></tr>
 *         <tr><td>DTO</td><td>接收请求参数</td><td>前端/调用方</td><td>✅ 应该含</td></tr>
 *         <tr><td>Entity</td><td>映射数据库表</td><td>数据库</td><td>❌ 不应含</td></tr>
 *         <tr><td>VO</td><td>返回响应数据</td><td>前端</td><td>❌ 不应含</td></tr>
 *       </table>
 *       ⚠️ <b>绝对不能让 Entity 直接作为 Controller 的入参</b>：
 *       ① 前端能直接设置 {@code id}、{@code status}、{@code version} 等内部字段，
 *          造成越权修改（如前端直接传 {@code status=40} 把订单改成已核销）；
 *       ② 数据库字段变更会直接变成接口变更，破坏兼容性。</li>
 *   <li><b>为什么分页参数要继承而不是每个 DTO 重复写</b>：
 *       分页参数（current/size）在所有列表接口里完全一致，
 *       抽到基类后，修改分页策略（如加上「最大 size 限制」）只需改一处。</li>
 *   <li><b>⚠️ 分页参数必须做上限校验</b>：{@code size} 不限制的话，
 *       恶意请求 {@code ?size=1000000} 会让数据库返回百万行，
 *       造成慢查询 + 内存溢出。这是最常见的接口安全漏洞之一。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@Schema(description = "分页查询基础参数")
public class PageQuery implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 当前页码，从 1 开始。
     */
    @Min(value = 1, message = "页码不能小于 1")
    @Schema(description = "当前页码，从 1 开始", example = "1", defaultValue = "1")
    private Long current = BizConstants.DEFAULT_PAGE_CURRENT;

    /**
     * 每页条数。
     *
     * <p>⚠️ 上限 {@link BizConstants#MAX_PAGE_SIZE}（100）是硬约束，
     * 防止恶意请求拖垮数据库。</p>
     */
    @Min(value = 1, message = "每页条数不能小于 1")
    @Max(value = 100, message = "每页条数不能超过 100")
    @Schema(description = "每页条数（最大 100）", example = "20", defaultValue = "20")
    private Long size = BizConstants.DEFAULT_PAGE_SIZE;

    /**
     * 获取当前页码，null 时返回默认值。
     *
     * <p><b>为什么要这个方法</b>：即使字段有默认值，
     * 前端显式传 {@code null} 时仍会覆盖默认值。
     * 提供该方法可保证调用方永远拿到有效值。</p>
     *
     * @return 有效页码
     */
    public long safeCurrent() {
        return current == null || current < 1 ? BizConstants.DEFAULT_PAGE_CURRENT : current;
    }

    /**
     * 获取每页条数，null 或超限时返回安全值。
     *
     * @return 有效每页条数
     */
    public long safeSize() {
        if (size == null || size < 1) {
            return BizConstants.DEFAULT_PAGE_SIZE;
        }
        return Math.min(size, BizConstants.MAX_PAGE_SIZE);
    }
}
