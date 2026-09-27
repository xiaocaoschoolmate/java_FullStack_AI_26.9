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
 * 运营端 - AI 知识文档管理实现。
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiDocumentAdminServiceImpl implements AiDocumentAdminService {

    private final AiDocumentMapper aiDocumentMapper;
    private final AiDocumentChunkMapper aiDocumentChunkMapper;
    // 【这三个依赖在干嘛】运营端知识库管理需要的三件套（Spring 构造器注入）：
    //   ① aiDocumentMapper —— 文档主表（标题、状态、分块数）；
    //   ② aiDocumentChunkMapper —— 文档分块表（一个文档会被切成很多块）；
    //   ③ vectorStoreService —— 向量库客户端（当前实现是 Redis Stack）。删文档时必须连它一起清。
    private final VectorStoreService vectorStoreService;

    @Override
    @Transactional(readOnly = true)
    // 【这个方法在干嘛】给运营端返回知识库文档列表，可按状态筛选。
    //   ① 为什么运营端需要它：RAG 的效果上限取决于知识库质量，运营必须能看到「哪些文档向量化失败了、为什么失败」，
    //      否则知识库出错时只能翻服务器日志，等于没人愿意维护。
    //   ② status 传 null 表示「查全部状态」（列表页默认视图）。
    public List<AiDocument> listDocuments(Integer status) {
        LambdaQueryWrapper<AiDocument> wrapper = new LambdaQueryWrapper<AiDocument>()
        // 【这行代码在干嘛】按状态过滤，但「只在 status 不为 null 时才拼这个条件」。
        //   ① 这是 MyBatis-Plus 条件构造器的「条件开关」重载：第一个参数是布尔，false 时整个条件不参与 SQL，
        //      等价于 XML 里常见的 <if test="status != null">，但不用写动态 SQL。
        //   ② 为什么用方法引用 AiDocument::getStatus 而不是字符串 "status"：改字段名时编译器会报错，
        //      而字符串写错了只能等运行时才发现。
                .eq(status != null, AiDocument::getStatus, status)
                .orderByDesc(AiDocument::getCreateTime);
        // ⚠️ 逻辑删除字段由 MyBatis-Plus 自动追加 deleted = 0，无需手写
        return aiDocumentMapper.selectList(wrapper);
    }

    /**
     * 删除知识文档。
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
    // 【这个方法在干嘛】删除一个知识文档 —— 三步走，缺一不可（顺序也是刻意设计的）。
    //   ① 先删向量库、② 再失效并逻辑删分块、③ 最后逻辑删文档。
    //   ② 整个方法在一个事务里（@Transactional），但注意：向量库是外部存储，不参与数据库事务，
    //      所以只能靠「先动外部、后动本地」+ 失败回滚来兜（见下面各步的注释）。
    public void deleteDocument(Long docId) {
        AiDocument document = aiDocumentMapper.selectById(docId);
        if (document == null) {
        // 【这段 if 在干嘛】文档不存在（或已被逻辑删除）时直接抛业务异常返回 404 语义。
        //   ① 为什么先查一次：MyBatis-Plus 的 selectById 会自动带上 deleted=0 条件，所以「已删除的文档」查出来就是 null，
        //      这样重复删除不会报错到底层，而是给出明确的业务提示。
        //   ② 为什么算「业务异常」而不是系统异常：用户传了个不存在的 ID，是参数问题，返回 404 而不是 500。
            throw new BizException(ResultCode.NOT_FOUND, "文档不存在或已被删除");
        }

        // ---------- ① 删除向量库中的向量（外部存储，失败则整体回滚） ----------
        // 【这行代码在干嘛】【第 1 步】把该文档在向量库里的所有向量删掉。
        //   ① 为什么必须最先做：向量库和 MySQL 是两个独立存储，没有分布式事务。
        //      若先删 MySQL 再删向量，一旦删向量失败，就会留下「库里查不到、但向量检索仍能命中」的孤儿向量 ——
        //      用户会收到基于已删文档的回答（幽灵知识），而运营在后台看不到该文档、无从排查。
        //   ② 反过来先删向量，最坏情况是「文档还在、内容暂时检索不到」，属于可发现、可重试修复的失败。
        //   ③ 这一步抛异常会让整个事务回滚，不会留下删了一半的数据。
        int removedVectors = vectorStoreService.deleteByDocId(docId);
        log.info("[知识库删除] 向量已清理: docId={}, removed={}", docId, removedVectors);

        // ---------- ② 失效 + 逻辑删除全部分块 ----------
        int invalidatedChunks = aiDocumentChunkMapper.update(null,
                new LambdaUpdateWrapper<AiDocumentChunk>()
                        .eq(AiDocumentChunk::getDocId, docId)
        // 【这段更新在干嘛】【第 2 步】把该文档的所有分块「置为失效 + 逻辑删除」。
        //   ① 为什么置 status=0 而不是物理 DELETE：这一列在检索时用于过滤（WHERE status = 1），
        //      置 0 后检索立刻查不到；同时保留数据便于事后追溯「这份知识原本是怎么切的」。
        //   ② 为什么还要 set(deleted, 1)：与项目的逻辑删除约定保持一致，所有查询默认带上 deleted=0。
        //   ③ 影响行数会打进日志，便于确认到底清了多少块。
                        .set(AiDocumentChunk::getStatus, 0)
                        .set(AiDocumentChunk::getDeleted, 1));

        // ---------- ③ 逻辑删除文档本身 ----------
        // 【这行代码在干嘛】【第 3 步】逻辑删除文档主记录本身。
    //   ① deleteById 在这里不是物理删除：BaseEntity 的 deleted 字段标了 @TableLogic，
    //      MyBatis-Plus 会把它改写成 UPDATE ... SET deleted=1，这是框架自动完成的。
    //   ② 为什么放在最后：它是「本地存储」的最后一步，前面向量和分块都清理干净了才收口。
        int deletedDocs = aiDocumentMapper.deleteById(docId);

        // 【这行日志在干嘛】记录删除结果：文档 ID、标题、失效了多少分块、删了几条文档。
        //   为什么要把三个计数都打出来：这三步是三个独立的存储操作，把各自的影响行数写进日志，
        //   出了问题（比如向量没删掉但文档没了）能立刻从日志看出是哪一步对不上。
        log.info("[知识库删除] 完成: docId={}, title={}, 分块失效={}, 文档删除={}",
                docId, document.getTitle(), invalidatedChunks, deletedDocs);
    }
}
