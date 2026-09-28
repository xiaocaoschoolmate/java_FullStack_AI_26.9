package com.smartreserve.common.result;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 全局响应码枚举
 *
 *集中定义所有「框架级 + 业务级」响应码，是前后端契约的唯一来源
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum ResultCode implements IResultCode {

    // ==================== 成功 ====================
    SUCCESS(0, "操作成功"),

    // ==================== 框架级错误（HTTP 语义对齐） ====================
    BAD_REQUEST(400, "请求参数不合法"),
    UNAUTHORIZED(401, "未登录或登录已过期"),
    FORBIDDEN(403, "没有操作权限"),
    NOT_FOUND(404, "请求的资源不存在"),
    METHOD_NOT_ALLOWED(405, "请求方法不支持"),
    PAYLOAD_TOO_LARGE(413, "上传文件过大"),
    TOO_MANY_REQUESTS(429, "请求过于频繁，请稍后再试"),
    INTERNAL_SERVER_ERROR(500, "系统繁忙，请稍后重试"),
    SERVICE_UNAVAILABLE(503, "服务暂时不可用"),

    // ==================== 1xxxx 用户 / 认证 / 权限 ====================
    USER_NOT_FOUND(10001, "用户不存在"),
    USER_MOBILE_EXISTS(10002, "该手机号已注册"),
    USER_DISABLED(10003, "账号已被冻结，请联系客服"),
    VERIFY_CODE_ERROR(10004, "验证码错误或已过期"),
    VERIFY_CODE_SEND_TOO_FREQUENT(10005, "验证码发送过于频繁"),
    TOKEN_INVALID(10006, "登录凭证无效，请重新登录"),
    TOKEN_EXPIRED(10007, "登录已过期，请重新登录"),
    OPS_USER_NOT_FOUND(10008, "运营账号不存在"),
    OPS_PASSWORD_ERROR(10009, "用户名或密码错误"),
    OPS_PERMISSION_DENIED(10010, "当前角色无此操作权限"),
    LOGIN_FAIL_LOCKED(10011, "连续登录失败次数过多，账号已临时锁定，请稍后再试"),
    OPS_USER_DISABLED(10012, "运营账号已被禁用，请联系管理员"),

    // ==================== 2xxxx 场次 / 票种 / 库存 ====================
    SESSION_NOT_FOUND(20001, "场次不存在或已下架"),
    SESSION_NOT_ON_SALE(20002, "该场次当前不在预约时间内"),
    SESSION_SALE_NOT_STARTED(20003, "预约尚未开始，请留意放票时间"),
    SESSION_SALE_ENDED(20004, "该场次已停止预约"),
    SESSION_ALREADY_STARTED(20005, "场次已开始，无法操作"),
    SESSION_STATUS_ILLEGAL(20006, "场次当前状态不允许该操作"),
    TICKET_TYPE_NOT_FOUND(20010, "票种不存在或已下架"),
    STOCK_NOT_ENOUGH(20011, "库存不足，手慢了"),
    STOCK_NOT_READY(20012, "库存尚未就绪，请稍后重试"),
    TICKET_SPEC_INVALID(20013, "票种配置不合法"),

    // ==================== 3xxxx 预约单 / 状态机 ====================
    ORDER_NOT_FOUND(30001, "预约单不存在"),
    ORDER_STATUS_ILLEGAL(30002, "当前订单状态不允许该操作"),
    ORDER_STATUS_TRANSFER_DENIED(30003, "非法的状态流转"),
    ORDER_EXPIRED(30004, "预约单已超时关闭"),
    ORDER_ALREADY_PAID(30005, "预约单已支付"),
    ORDER_NOT_BELONG_TO_USER(30006, "无权操作他人预约单"),
    ORDER_PER_USER_LIMIT_EXCEEDED(30007, "超出本场次限购数量"),
    ORDER_DUPLICATE_SUBMIT(30008, "请勿重复提交"),
    ORDER_QUANTITY_ILLEGAL(30009, "预约数量不合法"),
    ORDER_CANNOT_CANCEL(30010, "当前状态不可取消"),
    TICKET_ALREADY_CHECKED_IN(30011, "该票已核销"),
    TICKET_CHECK_IN_EXPIRED(30012, "不在核销时间范围内"),

    // ==================== 4xxxx 支付 / 退款 ====================
    PAYMENT_NOT_FOUND(40001, "支付流水不存在"),
    PAYMENT_AMOUNT_MISMATCH(40002, "支付金额与订单金额不一致"),
    PAYMENT_DUPLICATE(40003, "该订单已支付，请勿重复支付"),
    PAYMENT_CHANNEL_ERROR(40004, "支付渠道异常，请稍后重试"),
    PAYMENT_NOTIFY_VERIFY_FAILED(40005, "支付回调验签失败"),
    REFUND_NOT_ALLOWED(40006, "当前订单不支持退款"),
    REFUND_DEADLINE_PASSED(40007, "已超过可退款时间"),
    REFUND_IN_PROGRESS(40008, "退款处理中，请勿重复申请"),

    // ==================== 5xxxx AI 客服 / 知识库 ====================
    AI_MODULE_DISABLED(50001, "智能客服功能暂未启用"),
    AI_NO_KNOWLEDGE_MATCHED(50002, "抱歉，我暂时没有找到相关答案，已为您转接人工客服"),
    AI_LLM_CALL_FAILED(50003, "智能客服暂时不可用，请稍后重试"),
    AI_EMBEDDING_FAILED(50004, "文档向量化失败"),
    AI_DOCUMENT_PARSE_FAILED(50005, "文档解析失败，请确认文件格式"),
    AI_DOCUMENT_NOT_FOUND(50006, "知识文档不存在"),
    AI_CHAT_SESSION_NOT_FOUND(50007, "会话不存在"),
    AI_TICKET_ALREADY_HANDLED(50008, "该工单已被处理"),

    // ==================== 6xxxx 风控 / 限流 ====================
    RATE_LIMIT_EXCEEDED(60001, "当前操作人数过多，请稍后重试"),
    USER_IN_BLACKLIST(60002, "账号存在异常行为，已被限制操作"),
    RISK_DEVICE_DETECTED(60003, "检测到异常设备，请使用常用设备访问"),
    WAITLIST_NOT_FOUND(60004, "候补记录不存在"),
    WAITLIST_ALREADY_EXISTS(60005, "您已在该场次候补队列中"),
    WAITLIST_DISABLED(60006, "当前场次未开启候补");

    /**
     * 响应码
     */
    private final int code;

    /**
     * 默认提示文案（面向终端用户，避免暴露技术细节）
     */
    private final String message;
}
