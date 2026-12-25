package com.acme.shortener.web;

import static com.acme.shortener.web.HtmlEscaper.e;
import static com.acme.shortener.web.PageLayout.layout;

import com.acme.shortener.web.PageLayout.Csrf;
import java.util.List;
import java.util.Map;

/** The read-only analytics page of one link. */
public final class AnalyticsPage {

    static final String NO_CLICKS = "No clicks yet";

    private AnalyticsPage() {
    }

    /**
     * The read-only analytics page of one link: total clicks, a daily table and the top referrer hosts and
     * countries, exactly as returned by the analytics API. The short and target URLs are shown as escaped
     * text, never as links. The only form is the layout's sign-out.
     *
     * @param signOut   the CSRF token of the sign-out form
     * @param code      the link's code
     * @param shortUrl  the full short URL
     * @param targetUrl the destination, shown as text
     * @param analytics the analytics of the requested range
     */
    public static String analytics(Csrf signOut, String code, String shortUrl, String targetUrl,
            AnalyticsResponse analytics) {
        List<AnalyticsResponse.DailyCount> daily = analytics.daily();
        StringBuilder main = new StringBuilder(4096 + daily.size() * 96);
        main.append("<h1>Analytics for <span class=\"short-url\">").append(e(code)).append("</span></h1>\n")
                .append("<dl class=\"link-details\">\n")
                .append("<dt>Short URL</dt>\n<dd class=\"short-url\">").append(e(shortUrl)).append("</dd>\n")
                .append("<dt>Destination</dt>\n<dd class=\"target-url\">").append(e(targetUrl)).append("</dd>\n")
                .append("</dl>\n");
        if (!daily.isEmpty()) {
            String from = daily.getFirst().date().toString();
            String to = daily.getLast().date().toString();
            main.append("<p id=\"range\">Clicks from <time datetime=\"").append(e(from)).append("\">")
                    .append(e(from)).append("</time> to <time datetime=\"").append(e(to)).append("\">")
                    .append(e(to)).append("</time> (UTC days).</p>\n");
        }
        main.append("<p class=\"total\">Total clicks: <strong id=\"total-clicks\">")
                .append(analytics.total()).append("</strong></p>\n");
        if (analytics.total() == 0) {
            main.append("<p id=\"no-clicks\">").append(e(NO_CLICKS)).append("</p>\n");
        } else {
            main.append("<h2>Clicks per day</h2>\n");
            table(main, "daily-clicks", "Clicks per UTC day", "Date",
                    daily.stream().map(d -> Map.entry(d.date().toString(), d.count())).toList());
            main.append("<h2>Top referrers</h2>\n");
            table(main, "referrers", "Clicks per referrer host", "Referrer host",
                    analytics.referrers().stream().map(r -> Map.entry(r.domain(), r.count())).toList());
            main.append("<h2>Top countries</h2>\n");
            table(main, "countries", "Clicks per country", "Country",
                    analytics.countries().stream().map(c -> Map.entry(c.country(), c.count())).toList());
        }
        main.append("<p><a href=\"/app/links/new\">Create a link</a></p>\n");
        return layout("Analytics for " + code, signOut, main.toString());
    }

    /** A two-column table (label, clicks) with a caption and scoped header cells. */
    private static void table(StringBuilder html, String id, String caption, String labelHeader,
            List<Map.Entry<String, Long>> rows) {
        if (rows.isEmpty()) {
            html.append("<p id=\"").append(e(id)).append("-empty\">No data for this range.</p>\n");
            return;
        }
        html.append("<div class=\"table-wrap\">\n<table id=\"").append(e(id)).append("\">\n")
                .append("<caption>").append(e(caption)).append("</caption>\n")
                .append("<thead><tr><th scope=\"col\">").append(e(labelHeader))
                .append("</th><th scope=\"col\">Clicks</th></tr></thead>\n<tbody>\n");
        for (Map.Entry<String, Long> row : rows) {
            html.append("<tr><th scope=\"row\">").append(e(row.getKey())).append("</th><td>")
                    .append(row.getValue()).append("</td></tr>\n");
        }
        html.append("</tbody>\n</table>\n</div>\n");
    }
}
