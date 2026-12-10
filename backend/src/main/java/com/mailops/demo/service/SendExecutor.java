package com.mailops.demo.service;

import com.mailops.demo.mail.MailChannel;
import com.mailops.demo.mail.MailSender;
import com.mailops.demo.mail.Mask;
import com.mailops.demo.mail.TemplatePlaceholderException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 单封发送执行（架构方案 阶段④⑤⑥，三层职责里的"执行层"）。
 *
 * 一次处理一条明细：
 * 1. 取幂等占位（mail_recipient_op）——崩溃重启后同一人不再发第二次（M6-AC2 投递层）
 * 2. 逐封替换占位符（含 HMAC 退订链接）
 * 3. 调 MailSender（通道层不含重试不含限速）
 * 4. 回写状态：成功 → sent；可重试 → pending + 退避；不可重试 → failed/dead
 *
 * 不在这里做限速：限速由 Worker 循环在领取前统一取许可（全局 pacing）。
 */
@Service
public class SendExecutor {

    private static final Logger log = LoggerFactory.getLogger(SendExecutor.class);

    private final JdbcTemplate jdbc;
    private final MailChannel channel;
    private final Personalizer personalizer;
    private final RecipientWriter writer;
    private final DemoUserRepository demoUsers;

    public SendExecutor(JdbcTemplate jdbc, MailChannel channel,
                        Personalizer personalizer, RecipientWriter writer,
                        DemoUserRepository demoUsers) {
        this.jdbc = jdbc;
        this.channel = channel;
        this.personalizer = personalizer;
        this.writer = writer;
        this.demoUsers = demoUsers;
    }

    /** 批次发送上下文（一次领取内共享，避免逐封查库） */
    public record BatchContext(long batchId, String batchNo, String subject, String sender,
                               String renderedHtml, String fromName, int maxAttempts) {}

    public BatchContext loadContext(long batchId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT id, batch_no, subject, sender, rendered_html FROM mail_batch WHERE id = ?", batchId);
        if (rows.isEmpty()) return null;
        Map<String, Object> r = rows.get(0);
        return new BatchContext(
                ((Number) r.get("id")).longValue(),
                (String) r.get("batch_no"),
                (String) r.get("subject"),
                (String) r.get("sender"),
                (String) r.get("rendered_html"),
                null,
                4);   // attempts 1..3 重试，第 4 次失败进死信（M5-AC1）
    }

    /**
     * 处理一条已领取的明细。
     *
     * @return 本次结果，供 Worker 累加计数器
     */
    public RecipientWriter.Outcome execute(BatchContext ctx, MailQueue.Claimed item, int attempts) {
        // 0. 第二道防线（评审 B-6 / M7-3）：领取后、投递前，再查一次退订/内部标记。
        //    圈选（CollectionService）是第一道；这里兜住"提交后被退订/被标内部"的增量变化，
        //    以及任何绕过圈选的路径。命中则直接终态 failed，不投递、不重试。
        if (!demoUsers.sendable(item.userId())) {
            writer.releaseSendOp(item.id());
            writer.markFailed(item.id(), "UNSUBSCRIBED_OR_INTERNAL",
                    "收件人已退订或为内部账号，按合规要求不投递（发送前二次校验）");
            return RecipientWriter.Outcome.FAILED;
        }

        // 1. 幂等占位：已占位说明这封已被处理过（崩溃重启场景），直接回收租约不再重复投递
        if (!writer.claimSendOp(item.id())) {
            writer.markFailed(item.id(), "DUPLICATE_SUPPRESSED", "重复投递已抑制（幂等占位存在）");
            return RecipientWriter.Outcome.FAILED;
        }

        try {
            // 2. 逐封替换占位符（昵称从用户中心读，当前走 DemoUserRepository → demo_users）
            String nickname = demoUsers.nickname(item.userId());
            String html = personalizer.render(ctx.renderedHtml(), item.userId(), ctx.batchId(),
                    nickname, item.email());

            // 3. 调通道
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("X-Notify-Message-ID", ctx.batchId() + ":" + item.userId());
            headers.put("List-Unsubscribe", "<" + personalizer.unsubscribeUrl(item.userId(), ctx.batchId()) + ">");
            headers.put("List-Unsubscribe-Post", "List-Unsubscribe=One-Click");

            MailSender.SendRequest req = new MailSender.SendRequest(
                    item.email(), ctx.subject(), html, stripHtml(html),
                    senderAddress(ctx.sender()), ctx.fromName(), headers,
                    ctx.batchId() + ":" + item.userId());

            MailSender.SendResult result = channel.sender().send(req);

            if (result.success()) {
                writer.markSent(item.id(), channel.provider(), result.providerMsgId());
                log.debug("投递成功 batch={} recipient={} email={} msgId={}",
                        ctx.batchNo(), item.id(), Mask.forLog(item.email()), result.providerMsgId());
                return RecipientWriter.Outcome.SENT;
            }

            // 确认失败 → 释放幂等占位，允许重试（否则重试会被自己挡住）
            writer.releaseSendOp(item.id());

            if (result.retryable()) {
                RecipientWriter.Outcome o = writer.markRetryable(
                        item.id(), result.errorCode(), result.errorMsg(), attempts, ctx.maxAttempts());
                log.info("投递失败(可重试) batch={} recipient={} email={} attempts={} code={} -> {}",
                        ctx.batchNo(), item.id(), Mask.forLog(item.email()), attempts,
                        result.errorCode(), o);
                return o;
            }
            writer.markFailed(item.id(), result.errorCode(), result.errorMsg());
            log.warn("投递失败(不可重试) batch={} recipient={} email={} code={} msg={}",
                    ctx.batchNo(), item.id(), Mask.forLog(item.email()),
                    result.errorCode(), result.errorMsg());
            return RecipientWriter.Outcome.FAILED;

        } catch (TemplatePlaceholderException e) {
            // 占位符残留 / 退订链接缺失：合规硬要求，不投递、不重试
            writer.releaseSendOp(item.id());
            writer.markFailed(item.id(), "TEMPLATE_INVALID", e.getMessage());
            log.warn("邮件内容不合规，拒绝投递 batch={} recipient={} reason={}",
                    ctx.batchNo(), item.id(), e.getMessage());
            return RecipientWriter.Outcome.FAILED;
        } catch (ApiException e) {
            // 数据源开关拒绝（M2-AC7）：重试也不会变好，直落 failed，留明确原因
            writer.releaseSendOp(item.id());
            writer.markFailed(item.id(), "RECIPIENT_SOURCE_DISABLED", e.getMessage());
            log.error("收件人数据源不可用，停止投递该封 batch={} recipient={} reason={}",
                    ctx.batchNo(), item.id(), e.getMessage());
            return RecipientWriter.Outcome.FAILED;
        } catch (RuntimeException e) {
            // 未预期异常：释放占位，按可重试处理（宁可多试一次也不要误丢一封）
            writer.releaseSendOp(item.id());
            RecipientWriter.Outcome o = writer.markRetryable(
                    item.id(), "INTERNAL_ERROR", String.valueOf(e.getMessage()), attempts, ctx.maxAttempts());
            log.error("投递异常 batch={} recipient={} attempts={}", ctx.batchNo(), item.id(), attempts, e);
            return o;
        }
    }

    /** 批次 sender 字段可能是 "Name <a@b.com>" 形式，取纯地址 */
    static String senderAddress(String sender) {
        if (sender == null || sender.isBlank()) return null;
        int lt = sender.indexOf('<');
        int gt = sender.indexOf('>');
        if (lt >= 0 && gt > lt) return sender.substring(lt + 1, gt).trim();
        return sender.trim();
    }

    /** 纯文本兜底：去掉标签，避免没有 HTML 支持的客户端看到标签 */
    static String stripHtml(String html) {
        if (html == null) return "";
        return html.replaceAll("(?is)<(script|style)[^>]*>.*?</\\1>", "")
                   .replaceAll("(?s)<[^>]+>", " ")
                   .replaceAll("\\s+", " ")
                   .trim();
    }
}