package com.smartreserve.controller.admin;

import com.smartreserve.common.annotation.OpLog;
import com.smartreserve.common.result.Result;
import com.smartreserve.entity.AiDocument;
import com.smartreserve.service.AiDocumentAdminService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 运营端 - AI 知识文档管理接口。
 *
 * <p><b>为什么文档管理必须有后台页面</b>：RAG 的效果上限取决于知识库质量。
 * 运营需要能看到「哪些文档向量化失败、为什么失败」，
 * 否则知识库出错时只能靠翻应用日志，没人愿意用。</p>
 *
 * <p>⚠️ 上传接口不在本类里，而是复用
 * {@code POST /api/ai/chat/document/upload}（上传后异步向量化）。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Validated
@RestController
    // 【这个类在干嘛】运营端知识库管理：查文档列表 + 删除文档。
    //   ① 为什么放在 /api/admin/** 而不是给 C 端：知识库是「系统内容」，普通用户不该能查能删；
    //      加上拦截器会校验 userType=2，双重保证（路径前缀 + 账号类型）。
    //   ② ⚠️ 上传接口不在这里：上传复用 /api/ai/chat/document/upload（上传后异步向量化），
    //      本类只负责「查看」与「清理」，职责单一。
@RequestMapping("/api/admin/ai")
@RequiredArgsConstructor
@Tag(name = "运营端-知识库管理", description = "AI 知识文档的查询与删除")
public class AdminAiDocumentController {

    private final AiDocumentAdminService aiDocumentAdminService;

    /**
     * 文档列表。
     *
     * @param status 状态筛选（可空）
     */
    @Operation(summary = "文档列表", description = "查询知识库文档，含状态、分块数、失败原因")
    // 【这个接口在干嘛】返回知识库文档列表，支持按处理状态筛选。
    //   ① 为什么运营端需要它：RAG 的效果上限取决于知识库质量，运营必须能看到
    //      「哪些文档向量化失败了、失败原因是什么」，否则知识库出错时只能翻服务器日志，等于没人愿意维护。
    //   ② status 传 null 表示查全部（列表页默认视图）；状态码含 0待处理/10解析中/20向量化中/30已生效/40失败/50已下线。
    @GetMapping("/documents")
    public Result<List<AiDocument>> listDocuments(
            @Parameter(description = "状态：0待处理 10解析中 20向量化中 30已生效 40失败 50已下线")
            @RequestParam(required = false) Integer status) {

        return Result.ok(aiDocumentAdminService.listDocuments(status));
    }

    /**
     * 删除文档（下线 + 清理向量与分块）。
     *
     * @param docId 文档 ID
     */
    @Operation(summary = "删除文档", description = "逻辑删除文档，同时清理向量库与分块（不可恢复）")
    // 【这行注解在干嘛】删除文档也记操作审计（高危操作）。
    //   ① 为什么删知识库算高危：它直接影响 AI 客服的回答范围 —— 删错一份文档，
    //      用户就再也问不到那部分内容，而且现象是「AI 答不出来」，很难联想到是有人删了文档；
    //   ② 审计日志里会带上传人、删除人、时间与文档标题，出问题能立刻定位。
    @OpLog(action = "AI_DOCUMENT_DELETE", targetType = "AI_DOCUMENT",
            description = "删除知识库文档（含向量与分块清理）")
    // 【这个接口在干嘛】删除一个知识文档。注意它不只是删一张表 ——
    //   Service 层会按「先删向量库 → 再失效并逻辑删分块 → 最后逻辑删文档」三步执行，顺序不可颠倒：
    //   反了会留下「库里查不到、但向量检索仍能命中」的幽灵知识（用户会收到基于已删文档的回答）。
    //   三步都在同一个数据库事务里，但向量库是外部存储不参与事务，所以只能靠「先动外部」+ 失败回滚来兜。
    @DeleteMapping("/documents/{docId}")
    public Result<Void> deleteDocument(
            @Parameter(description = "文档ID", required = true)
            @PathVariable Long docId) {

        aiDocumentAdminService.deleteDocument(docId);
        return Result.ok();
    }
}
