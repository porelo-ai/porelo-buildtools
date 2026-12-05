package org.fuin.porelo.machines;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Chooses where a server is created: the first wanted type a location in the zone offers. */
final class HetznerPlacement {

    /**
     * Where a CI server may be created.
     *
     * <p>A zone rather than a location on purpose: a single location runs out - fsn1 offered zero
     * server types on 2026-09-06 while nbg1 and hel1 offered eighteen - and a hard-coded one fails
     * with "unsupported location for server type", which reads like a wrong type or a bad token
     * rather than a full datacentre.
     */
    private static final String NETWORK_ZONE = "eu-central";

    private final Api api;

    HetznerPlacement(Api api) {
        this.api = api;
    }

    /**
     * Picks the first wanted type that a location in the zone can actually serve right now.
     *
     * <p><strong>Ordered, so cheaper can be preferred without risking a run.</strong> A workflow
     * names the types it wants in the order it wants them and gets the first that is available;
     * naming one type instead means a run dies when that type is sold out.
     *
     * <p><strong>Availability, not adequacy.</strong> This moves on when a type is not
     * <em>offered</em>, never when it turns out too small for the work - a two-core machine that
     * exists will be used and the build will fail on it. The order is a price preference among
     * machines that can be created, and the smallest entry has to be one the job can actually run
     * on.
     *
     * <p>Asked rather than assumed: availability is per location and changes - fsn1 offered zero
     * server types on 2026-09-06 while nbg1 and hel1 offered eighteen - and Hetzner reports a
     * location that cannot serve a type the same way it reports a nonsense one.
     *
     * <p><strong>Asked of the server type, where the API keeps it now.</strong> Each type lists its
     * locations with whether it is {@code available} there; the zone of a location comes from
     * {@code /locations}. The {@code /datacenters} endpoint this read before answers 410 since
     * Hetzner removed it on 2026-10-01, which stopped every leg before it had a machine.
     *
     * @param types Types to try, in order.
     * @return The type to create and where.
     * @throws IOException If nothing in the zone offers any of them, saying what was asked.
     */
    List<Placement> placements(List<String> types) throws IOException {
        final Map<String, String> zones = new java.util.LinkedHashMap<>();
        for (final Map<String, Object> location : api.all("/locations", "locations")) {
            zones.put(Values.text(location, "name"), Values.text(location, "network_zone"));
        }
        final List<Placement> found = new ArrayList<>();
        final List<String> tried = new ArrayList<>();
        for (final String type : types) {
            final List<Map<String, Object>> known =
                    api.all("/server_types?name=" + type, "server_types");
            if (known.isEmpty()) {
                tried.add(type + "=no such type");
                continue;
            }
            final List<String> where = new ArrayList<>();
            for (final Map<String, Object> location :
                    Values.objects(known.getFirst(), "locations")) {
                final String here = Values.text(location, "name");
                if (!NETWORK_ZONE.equals(zones.get(here))) {
                    continue;
                }
                if (Boolean.TRUE.equals(location.get("available"))) {
                    // The rate, because the reason for an ordered list is money and a run that does
                    // not say what it chose to spend cannot be checked against the bill.
                    System.out.println(
                            "location " + here + " has " + type + hourly(known.getFirst(), here));
                    found.add(new Placement(type, here));
                    break;
                }
                where.add(here);
            }
            if (where.size() > 0 && found.stream().noneMatch(each -> each.type().equals(type))) {
                tried.add(type + "=not offered in " + String.join("/", where));
            }
        }
        if (found.isEmpty()) {
            throw new IOException(
                    "no location in "
                            + NETWORK_ZONE
                            + " currently offers any of "
                            + types
                            + ": "
                            + String.join("; ", tried));
        }
        return found;
    }

    /**
     * Returns what a type costs per hour where it will be created.
     *
     * @param type The server type as the API describes it.
     * @param location Where it will be created.
     * @return Something to append to a line, or an empty string when the API gave no price.
     */
    private static String hourly(Map<String, Object> type, String location) {
        for (final Map<String, Object> price : Values.objects(type, "prices")) {
            if (location.equals(Values.text(price, "location"))) {
                final String gross = Values.text(Values.object(price, "price_hourly"), "gross");
                if (!gross.isBlank()) {
                    // Trimmed: the API answers with eight decimal places, which is noise in a log.
                    return " at " + trimmed(gross) + " EUR/h";
                }
            }
        }
        return "";
    }

    /**
     * Returns a price with as many decimals as anybody reads.
     *
     * @param price What the API said.
     * @return The same number, to four decimals.
     */
    static String trimmed(String price) {
        try {
            return new java.math.BigDecimal(price)
                    .setScale(4, java.math.RoundingMode.HALF_UP)
                    .toPlainString();
        } catch (NumberFormatException ex) {
            return price;
        }
    }

    /**
     * What will be created and where.
     *
     * @param type The Hetzner server type.
     * @param location Where it can be created.
     */
    record Placement(String type, String location) {}
}
