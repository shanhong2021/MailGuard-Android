package com.mailguard.android;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 四分类判定：人工名单优先于自动识别；自动只识别验证码关键词，其余默认灰箱。 */
public class Classifier {
    public static final String[] KEYWORDS = {
            "验证码", "認証コード", "verify code", "confirmation code",
            "一次性密码", "認証番号", "確認コード"
    };

    public static List<String> verifyHits(ImapClient.Mail mail) {
        String text = ((mail.subject == null ? "" : mail.subject) + "\n" +
                (mail.body == null ? "" : mail.body)).toLowerCase(Locale.ROOT);
        List<String> hits = new ArrayList<>();
        for (String kw : KEYWORDS) {
            if (text.contains(kw.toLowerCase(Locale.ROOT))) hits.add(kw);
        }
        return hits;
    }

    public static class Result {
        public final String category;
        public final String reason;
        Result(String category, String reason) {
            this.category = category;
            this.reason = reason;
        }
    }

    public static Result classify(ImapClient.Mail mail, Map<String, String> rules) {
        String manual = rules.get(Store.norm(mail.sender));
        if (manual != null) {
            switch (manual) {
                case Store.CAT_CODE: return new Result(Store.CAT_CODE, "命中验证码名单（人工优先）");
                case Store.CAT_WHITE: return new Result(Store.CAT_WHITE, "命中白名单（人工优先于自动识别），留在收件箱");
                case Store.CAT_BLACK: return new Result(Store.CAT_BLACK, "命中黑名单（人工优先）");
                case Store.CAT_GREY: return new Result(Store.CAT_GREY, "命中灰名单（人工优先）");
            }
        }
        List<String> hits = verifyHits(mail);
        if (!hits.isEmpty()) {
            return new Result(Store.CAT_CODE, "自动识别验证码关键词：" + String.join("、", hits));
        }
        return new Result(Store.CAT_GREY, "非验证码且不在白/黑名单，自动进入灰箱");
    }

    public static String shortName(String cat) {
        switch (cat) {
            case Store.CAT_CODE: return "码";
            case Store.CAT_WHITE: return "白";
            case Store.CAT_BLACK: return "黑";
            default: return "灰";
        }
    }

    public static String categoryName(String cat) {
        switch (cat) {
            case Store.CAT_CODE: return "码箱";
            case Store.CAT_WHITE: return "白箱";
            case Store.CAT_BLACK: return "黑名单";
            default: return "灰箱";
        }
    }
}
