package com.smartreserve.service;

import com.smartreserve.entity.AiDocument;

import java.util.List;

/**
 * 运营端 - AI 知识文档管理服务。
 *
 * <p>与 {@code AiChatService} 的分工：
 * 后者面向「用户提问」，本接口面向「运营维护知识库」，
 * 因此这里会暴露文档的状态、失败原因、分块数等运营关心的信息。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public interface AiDocumentAdminService {

    /**
     * 查询文档列表（按创建时间倒序）。
     *
     * @param status 状态筛选，可空：0待处理 10解析中 20向量化中 30已生效 40失败 50已下线
     */
    List<AiDocument> listDocuments(Integer status);

    /**
     * 下线并删除一个知识文档。
     *
     * <p>三步都必须做，缺一不可：
     * ① 删除向量库中的向量（否则检索仍会命中已删文档，AI 会答出「幽灵知识」）；
     * ② 失效并逻辑删除全部分块；
     * ③ 逻辑删除文档本身。</p>
     *
     * @param docId 文档 ID
     */
    void deleteDocument(Long docId);
}