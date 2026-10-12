package com.smartreserve.service;

import com.smartreserve.entity.AuditLog;

/**
 * 操作审计服务接口  异步落库审计日志，保证「审计失败不影响业务」
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public interface AuditLogService {

    /**
     * 异步保存审计日志
     *
     * @param auditLog 审计日志实体（opsUserId / action / ip 等字段需已填好）
     */
    void saveAsync(AuditLog auditLog);

    /**
     * 同步保存审计日志（用于「必须确保记录成功」的场景，如资金相关操作）
     *
     * @param auditLog 审计日志实体
     */
    void saveSync(AuditLog auditLog);
}
