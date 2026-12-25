package com.acme.shortener.service;

import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Maps a User-Agent string to coarse device and browser buckets with JDK regex rules. The
 * User-Agent itself is never stored or returned.
 */
@Component
public class UserAgentClassifier {

    /** Only the first part of very long User-Agent strings is inspected. */
    static final int MAX_INSPECTED_LENGTH = 512;

    /** Device bucket, with the lowercase label stored in analytics. */
    public enum Device {
        DESKTOP, MOBILE, TABLET, BOT, OTHER;

        public String label() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /** Browser bucket, with the lowercase label stored in analytics. */
    public enum Browser {
        CHROME, FIREFOX, SAFARI, EDGE, OTHER;

        public String label() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    private static final Pattern BOT = Pattern.compile(
            "bot\\b|bot/|crawl|spider|slurp|mediapartners|facebookexternalhit|bingpreview|headlesschrome"
                    + "|curl/|wget/|python-requests|python-urllib|go-http-client|java/|okhttp|libwww-perl"
                    + "|httpclient|axios/|node-fetch|lighthouse|pingdom|uptimerobot|monitor",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TABLET = Pattern.compile(
            "ipad|tablet|kindle|silk/|playbook|nexus (7|9|10)\\b|sm-t\\d", Pattern.CASE_INSENSITIVE);
    private static final Pattern ANDROID = Pattern.compile("android", Pattern.CASE_INSENSITIVE);
    private static final Pattern MOBILE_TOKEN = Pattern.compile("mobile", Pattern.CASE_INSENSITIVE);
    private static final Pattern MOBILE = Pattern.compile(
            "mobi|iphone|ipod|windows phone|blackberry|bb10|opera mini|iemobile|webos",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DESKTOP = Pattern.compile(
            "windows nt|macintosh|mac os x|x11|linux|cros|freebsd|openbsd", Pattern.CASE_INSENSITIVE);

    private static final Pattern EDGE = Pattern.compile("\\b(edg|edge|edga|edgios)/", Pattern.CASE_INSENSITIVE);
    private static final Pattern OTHER_BROWSER = Pattern.compile(
            "\\b(opr|opera|samsungbrowser|yabrowser|ucbrowser|vivaldi|msie|trident)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern FIREFOX = Pattern.compile("\\b(firefox|fxios)/", Pattern.CASE_INSENSITIVE);
    private static final Pattern CHROME = Pattern.compile("\\b(chrome|crios|chromium)/", Pattern.CASE_INSENSITIVE);
    private static final Pattern SAFARI = Pattern.compile("\\bversion/[\\d.]+.*\\bsafari/", Pattern.CASE_INSENSITIVE);

    public Device device(String userAgent) {
        String ua = normalise(userAgent);
        if (ua == null) {
            return Device.OTHER;
        }
        if (BOT.matcher(ua).find()) {
            return Device.BOT;
        }
        if (TABLET.matcher(ua).find()) {
            return Device.TABLET;
        }
        boolean android = ANDROID.matcher(ua).find();
        if (android && !MOBILE_TOKEN.matcher(ua).find()) {
            // Android without the "Mobile" token is a tablet by Google's convention.
            return Device.TABLET;
        }
        if (android || MOBILE.matcher(ua).find()) {
            return Device.MOBILE;
        }
        if (DESKTOP.matcher(ua).find()) {
            return Device.DESKTOP;
        }
        return Device.OTHER;
    }

    public Browser browser(String userAgent) {
        String ua = normalise(userAgent);
        if (ua == null) {
            return Browser.OTHER;
        }
        if (EDGE.matcher(ua).find()) {
            return Browser.EDGE;
        }
        if (OTHER_BROWSER.matcher(ua).find()) {
            return Browser.OTHER;
        }
        if (FIREFOX.matcher(ua).find()) {
            return Browser.FIREFOX;
        }
        if (CHROME.matcher(ua).find()) {
            return Browser.CHROME;
        }
        if (SAFARI.matcher(ua).find()) {
            return Browser.SAFARI;
        }
        return Browser.OTHER;
    }

    private static String normalise(String userAgent) {
        if (userAgent == null || userAgent.isBlank()) {
            return null;
        }
        return userAgent.length() > MAX_INSPECTED_LENGTH
                ? userAgent.substring(0, MAX_INSPECTED_LENGTH)
                : userAgent;
    }
}
