package com.chatchat.chat.task.notification;


import com.chatchat.agents.protocol.ModelProtocolJson;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class NotificationContentFormatterTest {

    @Test
    void preservesMarkdownAndProjectsHeadingAndListRanges() {
        String fixedAnswer = "# 风险日报\n- 系统运行正常\n- 无新增告警";

        Map<String, Object> protocol = new NotificationContentFormatter().format(fixedAnswer);

        assertThat(protocol).containsEntry("version", NotificationContentFormatter.PROTOCOL_VERSION)
            .containsEntry("title", "风险日报")
            .containsEntry("sourceContent", fixedAnswer)
            .containsEntry("sourceSha256", ModelProtocolJson.sha256Hex(fixedAnswer));
        assertThat((List<?>) protocol.get("blocks")).hasSize(2);
    }

    @Test
    void coversPlainTextWithoutRewriting() {
        String fixedAnswer = "固定标题\n第一条\n第二条";

        Map<String, Object> protocol = new NotificationContentFormatter()
            .format(fixedAnswer);

        assertThat(protocol).containsEntry("title", "固定标题").containsEntry("sourceContent", fixedAnswer);
        List<Map<String, Object>> blocks = (List<Map<String, Object>>) protocol.get("blocks");
        assertThat(blocks).hasSize(1);
        assertThat(blocks.get(0)).containsEntry("type", "PARAGRAPH")
            .containsEntry("startLine", 1).containsEntry("endLine", 3);
    }

    @Test
    void smsTitleIsOnlyAShortVerbatimExtraction() {
        String fixedAnswer = "这是一个长度超过短信标题限制的固定答案标题，用于验证短信仅发送短简报而不是完整答案正文\n完整正文内容";

        String title = new NotificationContentFormatter()
            .extractTitle(fixedAnswer, 20);

        assertThat(title).hasSize(20);
        assertThat(fixedAnswer).startsWith(title);
    }

    @Test
    void titleRemovesMarkdownHeadingMarkersOnly() {
        String fixedAnswer = "### 今日市场热点分析\n正文保持不变";

        Map<String, Object> protocol = new NotificationContentFormatter()
            .format(fixedAnswer);

        assertThat(protocol).containsEntry("title", "今日市场热点分析")
            .containsEntry("sourceContent", fixedAnswer)
            .containsEntry("sourceSha256", ModelProtocolJson.sha256Hex(fixedAnswer));
    }

}
