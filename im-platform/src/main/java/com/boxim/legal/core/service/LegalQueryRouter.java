package com.boxim.legal.core.service;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Rule-only router placed in front of the fixed retrieve-generate-verify pipeline.
 * Rules are deliberately conservative: anything unclear goes to GENERAL, the full pipeline.
 */
@Component
public class LegalQueryRouter {
    public enum RouteType { ARTICLE_LOOKUP, CONTRACT_CLAUSE, GENERAL, OUT_OF_SCOPE }

    public record Route(RouteType type, Set<Integer> articles, String reason) {
    }

    private static final Pattern STATUTE_ARTICLE = Pattern.compile(
            "(?:法|法典|条例|规定|办法|解释|细则)\\s*第?\\s*[零〇一二两三四五六七八九十百千万0-9]+\\s*条");
    private static final List<String> CONTRACT_TERMS = List.of(
            "合同", "条款", "协议", "补充条款", "约定", "签的", "这份", "我签");
    private static final List<String> RENTAL_SCOPE_TERMS = List.of(
            "租赁", "租房", "出租", "承租", "房东", "租客", "租金", "押金", "房屋", "住房",
            "维修", "转租", "退租", "腾退", "租约", "租期", "租多久", "房产证", "不动产权",
            "房租", "房子", "房主", "租来", "租的", "租给", "续租", "退房", "中介", "二房东", "群租");
    private static final List<String> NON_RENTAL_DOMAIN_TERMS = List.of(
            "医院", "手术", "医疗", "误工费", "交通事故", "劳动", "工资", "离婚", "借款", "刑事");
    private static final List<String> NON_LEGAL_TASK_TERMS = List.of(
            "写代码", "写周报", "翻译一下", "天气");
    /** Tasks that stay out of scope even when they mention a landlord or tenant ("写一首赞美房东的诗"). */
    private static final Pattern NON_LEGAL_TASK = Pattern.compile(
            "写.{0,8}(?:诗|小说|歌词|作文)|微积分|数学题|股票|基金|彩票");
    // "合同" alone is not rental evidence: "劳动合同" must still fall into the non-rental domain check.
    private static final List<String> RENTAL_FACT_TERMS = List.of(
            "房东", "租客", "承租人", "出租人", "出租屋", "租金", "房租", "押金", "退租", "维修",
            "转租", "租期", "租赁合同", "租房合同", "房产证", "有权出租", "出租权", "租赁住房");

    /** Routes a follow-up asked inside a contract-bound agent conversation. */
    public Route route(String query) {
        String text = query == null ? "" : query;
        if (NON_LEGAL_TASK.matcher(text).find()) {
            return new Route(RouteType.OUT_OF_SCOPE, Set.of(), "non-legal-task");
        }
        boolean rentalFact = containsAny(text, RENTAL_FACT_TERMS);
        if (!rentalFact && containsAny(text, NON_LEGAL_TASK_TERMS)) {
            return new Route(RouteType.OUT_OF_SCOPE, Set.of(), "non-legal-task");
        }
        if (!rentalFact && containsAny(text, NON_RENTAL_DOMAIN_TERMS)) {
            return new Route(RouteType.OUT_OF_SCOPE, Set.of(), "non-rental-domain");
        }
        Set<Integer> articles = LegalArticleReference.extract(text);
        boolean contractTerm = containsAny(text, CONTRACT_TERMS);
        if (!articles.isEmpty() && (STATUTE_ARTICLE.matcher(text).find() || !contractTerm)) {
            return new Route(RouteType.ARTICLE_LOOKUP, articles, "article-reference");
        }
        if (contractTerm) {
            // "合同第5条" refers to the tenant's contract clause, not a statute article.
            return new Route(RouteType.CONTRACT_CLAUSE, Set.of(), "contract-term");
        }
        return new Route(RouteType.GENERAL, Set.of(), "default");
    }

    /** Stricter scope check for the standalone knowledge Q&A, which has no contract to anchor the question. */
    public boolean isRentalQuestion(String query) {
        if (query == null || query.contains("医院") || query.contains("手术") || query.contains("医疗")
                || NON_LEGAL_TASK.matcher(query).find()) {
            return false;
        }
        if (!containsAny(query, RENTAL_SCOPE_TERMS)) {
            return false;
        }
        return !containsAny(query, NON_RENTAL_DOMAIN_TERMS) || containsAny(query, RENTAL_FACT_TERMS);
    }

    private boolean containsAny(String text, List<String> terms) {
        return terms.stream().anyMatch(text::contains);
    }
}
