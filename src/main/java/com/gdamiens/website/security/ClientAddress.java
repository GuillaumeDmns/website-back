package com.gdamiens.website.security;

import jakarta.servlet.http.HttpServletRequest;

/**
 * The address the limits per IP count: an IPv4 address whole, the first 64 bits of an IPv6 one, which are one
 * connection: a subscriber has every address behind them, and a new one at each request would get a new budget.
 */
public final class ClientAddress {

    private ClientAddress() {
    }

    public static String of(HttpServletRequest request) {
        return network(request.getRemoteAddr());
    }

    /** Reads the text of the address only: never a name to resolve. What isn't an address is kept as it is. */
    static String network(String address) {
        if (address == null || !address.contains(":")) {
            return address;
        }
        // IPv4 written as IPv6 (::ffff:203.0.113.1)
        if (address.contains(".")) {
            return address.substring(address.lastIndexOf(':') + 1);
        }
        int zone = address.indexOf('%');
        String text = zone < 0 ? address : address.substring(0, zone);
        int gap = text.indexOf("::");
        String[] first = (gap < 0 ? text : text.substring(0, gap)).split(":");
        String[] last = gap < 0 || gap + 2 == text.length() ? new String[0] : text.substring(gap + 2).split(":");
        StringBuilder network = new StringBuilder();
        for (int group = 0; group < 4; group++) {
            // The groups "::" stands for are zeros, up to those written after it
            int fromEnd = last.length - (8 - group);
            String value = group < first.length && !first[group].isEmpty() ? first[group]
                : gap >= 0 && fromEnd >= 0 ? last[fromEnd] : "0";
            network.append(stripZeros(value)).append(':');
        }
        return network.append(":/64").toString().toLowerCase();
    }

    private static String stripZeros(String group) {
        String stripped = group.replaceFirst("^0+", "");
        return stripped.isEmpty() ? "0" : stripped;
    }
}
