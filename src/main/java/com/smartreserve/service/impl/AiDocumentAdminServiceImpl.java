package com.smartreserve.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.smartreserve.ai.service.VectorStoreService;
import com.smartreserve.common.exception.BizException;
import com.smartreserve.common.result.ResultCode;
import com.smartreserve.entity.AiDocument;
import com.smartreserve.entity.AiDocumentChunk;
import com.smartreserve.mapper.AiDocumentChunkMapper;
import com.smartreserve.mapper.AiDocumentMapper;
import com.smartreserve.service.AiDocumentAdminService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 运营端 - AI 知识文档管理实现
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiDocumentAdminServiceImpl implements AiDocumentAdminService {

    private final AiDocumentMapper aiDocumentMapper; //文档主表（标题、状态、分块数）
    private final AiDocumentChunkMapper aiDocumentChunkMapper; // 文档分块表（一个文档会被切成很多块）
    private final VectorStoreService vectorStoreService; // 向量库客户端（当前实现是 Redis Stack）删文档时必须连它一起清

    @Override
    @Transactional(readOnly = true)
    // 给运营端返回知识库文档列表，可按状态筛选。
    public List<AiDocument> listDocuments(Integer status) {
        LambdaQueryWrapper<AiDocument> wrapper = new LambdaQueryWrapper<AiDocument>()
                // 按状态过滤，但「只在 status 不为 null 时才拼这个条件」
                .eq(status != null, AiDocument::getStatus, status)
                .orderByDesc(AiDocument::getCreateTime);
        //逻辑删除字段由 MyBatis-Plus 自动追加 deleted = 0，无需手写
        return aiDocumentMapper.selectList(wrapper);
    }

    /**
     * 删除知识文档
     *
     * <p><b>⚠️ 为什么第 ① 步「先删向量」不能放到最后</b>：
     * 向量库与 MySQL 是两个独立存储，没有分布式事务。
     * 若先删 MySQL 再删向量，一旦删向量失败，就会留下「库里查不到、
     * 但向量检索仍能命中」的孤儿向量 —— 用户会收到基于已删文档的回答，
     * 且运营在后台看不到该文档（无从排查）。反过来先删向量，
     * 最坏情况是文档保留、内容暂时检索不到，运营可以重试删除，
     * 属于「可发现、可修复」的失败。</p>
     *
     * <p>这也正是本项目坚持「向量不进 MySQL」时必须额外承担的代价：
     * 双存储一致性只能靠「先动外部、后动本地 + 对账兜底」来控制。</p>
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    //   ① 先删向量库、② 再失效并逻辑删分块、③ 最后逻辑删文档。
    //   ② 整个方法在一个事务里（@Transactional），但注意：向量库是外部存储，不参与数据库事务，
    //      所以只能靠「先动外部、后动本地」+ 失败回滚来兜（见下面各步的注释）。
    public void deleteDocument(Long docId) {
        AiDocument document = aiDocumentMapper.selectById(docId);
        if (document == null) {
        // 文档不存在（或已被逻辑删除）时直接抛业务异常返回 404 语义。
            throw new BizException(ResultCode.NOT_FOUND, "文档不存在或已被删除");
        }

        // ---------- ① 删除向量库中的向量（外部存储，失败则整体回滚） ----------
        // 把该文档在向量库里的所有向量删掉
        int removedVectors = vectorStoreService.deleteByDocId(docId);
        log.info("[知识库删除] 向量已清理: docId={}, removed={}", docId, removedVectors);

        // ---------- ② 失效 + 逻辑删除全部分块 ----------
        int invalidatedChunks = aiDocumentChunkMapper.update(null,
                new LambdaUpdateWrapper<AiDocumentChunk>()
                        .eq(AiDocumentChunk::getDocId, docId)
                        // 把该文档的所有分块「置为失效 + 逻辑删除」
                        .set(AiDocumentChunk::getStatus, 0)
                        .set(AiDocumentChunk::getDeleted, 1));

        // ---------- ③ 逻辑删除文档本身 ----------
        // 逻辑删除文档主记录本身
        int deletedDocs = aiDocumentMapper.deleteById(docId);

        //记录删除结果：文档 ID、标题、失效了多少分块、删了几条文档。
        log.info("[知识库删除] 完成: docId={}, title={}, 分块失效={}, 文档删除={}",
                docId, document.getTitle(), invalidatedChunks, deletedDocs);
    }
}
