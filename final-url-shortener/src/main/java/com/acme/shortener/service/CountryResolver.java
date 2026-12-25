package com.acme.shortener.service;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.ClickDimensions;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Resolves the country of an IP address from an in-memory range table, loaded once at startup from a
 * CSV with lines {@code start_ip,end_ip,country} (e.g. DB-IP Lite country). IPv4 and IPv6 ranges are
 * kept in separate sorted arrays and looked up by binary search. Without a configured CSV, or when no
 * range matches, the country is {@code unknown}. IP addresses are never logged.
 */
@Component
public class CountryResolver {

    private static final Logger log = LoggerFactory.getLogger(CountryResolver.class);
    private static final Pattern IPV4_LITERAL = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");
    private static final Pattern IPV6_LITERAL = Pattern.compile("^[0-9A-Fa-f:.]+$");
    private static final Pattern COUNTRY = Pattern.compile("^[A-Z]{2}$");

    private final long[] v4Starts;
    private final long[] v4Ends;
    private final String[] v4Countries;
    private final BigInteger[] v6Starts;
    private final BigInteger[] v6Ends;
    private final String[] v6Countries;

    @Autowired
    public CountryResolver(ShortenerProperties properties) {
        this(csvPathOf(properties));
    }

    /**
     * @param csvPath the country CSV, or {@code null} for no GeoIP data (everything resolves to unknown)
     * @throws UncheckedIOException if a configured CSV cannot be read, so a broken deployment fails fast
     */
    public CountryResolver(Path csvPath) {
        List<V4Range> v4 = new ArrayList<>();
        List<V6Range> v6 = new ArrayList<>();
        if (csvPath != null) {
            load(csvPath, v4, v6);
            log.info("Loaded GeoIP country table: {} IPv4 and {} IPv6 ranges", v4.size(), v6.size());
        } else {
            log.info("No GeoIP CSV configured (shortener.geoip.csv-path); country resolves to 'unknown'");
        }
        v4.sort(Comparator.comparingLong(V4Range::start));
        v6.sort(Comparator.comparing(V6Range::start));
        v4Starts = new long[v4.size()];
        v4Ends = new long[v4.size()];
        v4Countries = new String[v4.size()];
        for (int i = 0; i < v4.size(); i++) {
            v4Starts[i] = v4.get(i).start();
            v4Ends[i] = v4.get(i).end();
            v4Countries[i] = v4.get(i).country();
        }
        v6Starts = new BigInteger[v6.size()];
        v6Ends = new BigInteger[v6.size()];
        v6Countries = new String[v6.size()];
        for (int i = 0; i < v6.size(); i++) {
            v6Starts[i] = v6.get(i).start();
            v6Ends[i] = v6.get(i).end();
            v6Countries[i] = v6.get(i).country();
        }
    }

    /** Returns the ISO 3166-1 alpha-2 country of the IP literal, or {@code unknown}. */
    public String resolve(String ip) {
        InetAddress address = parseLiteral(ip);
        if (address instanceof Inet4Address v4) {
            return lookupV4(toLong(v4.getAddress()));
        }
        if (address instanceof Inet6Address v6) {
            return lookupV6(new BigInteger(1, v6.getAddress()));
        }
        return ClickDimensions.UNKNOWN;
    }

    private String lookupV4(long ip) {
        int lo = 0;
        int hi = v4Starts.length - 1;
        int candidate = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (v4Starts[mid] <= ip) {
                candidate = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return candidate >= 0 && ip <= v4Ends[candidate] ? v4Countries[candidate] : ClickDimensions.UNKNOWN;
    }

    private String lookupV6(BigInteger ip) {
        int lo = 0;
        int hi = v6Starts.length - 1;
        int candidate = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (v6Starts[mid].compareTo(ip) <= 0) {
                candidate = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return candidate >= 0 && ip.compareTo(v6Ends[candidate]) <= 0
                ? v6Countries[candidate]
                : ClickDimensions.UNKNOWN;
    }

    private static Path csvPathOf(ShortenerProperties properties) {
        String path = properties.geoip() == null ? null : properties.geoip().csvPath();
        return path == null || path.isBlank() ? null : Path.of(path.trim());
    }

    private static void load(Path csvPath, List<V4Range> v4, List<V6Range> v6) {
        int skipped = 0;
        try (BufferedReader reader = Files.newBufferedReader(csvPath, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] cols = line.split(",");
                if (cols.length < 3) {
                    skipped++;
                    continue;
                }
                InetAddress start = parseLiteral(unquote(cols[0]));
                InetAddress end = parseLiteral(unquote(cols[1]));
                String country = unquote(cols[2]).toUpperCase(Locale.ROOT);
                if (start == null || end == null || !COUNTRY.matcher(country).matches()) {
                    skipped++;
                    continue;
                }
                if (start instanceof Inet4Address s && end instanceof Inet4Address e) {
                    long from = toLong(s.getAddress());
                    long to = toLong(e.getAddress());
                    if (from <= to) {
                        v4.add(new V4Range(from, to, country));
                        continue;
                    }
                } else if (start instanceof Inet6Address s && end instanceof Inet6Address e) {
                    BigInteger from = new BigInteger(1, s.getAddress());
                    BigInteger to = new BigInteger(1, e.getAddress());
                    if (from.compareTo(to) <= 0) {
                        v6.add(new V6Range(from, to, country));
                        continue;
                    }
                }
                skipped++;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read GeoIP CSV configured in shortener.geoip.csv-path", e);
        }
        if (skipped > 0) {
            log.warn("Skipped {} unparseable lines in the GeoIP CSV", skipped);
        }
    }

    private static String unquote(String value) {
        String v = value.trim();
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
            v = v.substring(1, v.length() - 1).trim();
        }
        return v;
    }

    /** Parses an IP literal only; never performs a DNS lookup. Returns null for anything else. */
    static InetAddress parseLiteral(String ip) {
        if (ip == null) {
            return null;
        }
        String value = ip.trim();
        if (value.startsWith("[") && value.endsWith("]")) {
            value = value.substring(1, value.length() - 1);
        }
        if (value.isEmpty() || value.length() > 45) {
            return null;
        }
        boolean v4 = IPV4_LITERAL.matcher(value).matches();
        boolean v6 = value.indexOf(':') >= 0 && IPV6_LITERAL.matcher(value).matches();
        if (!v4 && !v6) {
            return null;
        }
        if (v4) {
            for (String part : value.split("\\.")) {
                if (Integer.parseInt(part) > 255) {
                    return null;
                }
            }
        }
        try {
            return InetAddress.getByName(value);
        } catch (UnknownHostException | RuntimeException e) {
            return null;
        }
    }

    private static long toLong(byte[] bytes) {
        long value = 0;
        for (byte b : bytes) {
            value = (value << 8) | (b & 0xFF);
        }
        return value;
    }

    private record V4Range(long start, long end, String country) {
    }

    private record V6Range(BigInteger start, BigInteger end, String country) {
    }
}
