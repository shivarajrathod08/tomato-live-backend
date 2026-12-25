package com.tomatolive.load;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

public final class DispatchLoadInvariantVerifier {

    private DispatchLoadInvariantVerifier() {
    }

    public static InvariantResult verify(JdbcTemplate jdbcTemplate) {
        int duplicateActiveAssignments = count(jdbcTemplate,
                "SELECT COUNT(*) FROM ("
                        + "SELECT order_id FROM rider_assignments "
                        + "WHERE status = 'ACTIVE' GROUP BY order_id HAVING COUNT(*) > 1"
                        + ") duplicates");
        int riderCapacityViolations = count(jdbcTemplate,
                "SELECT COUNT(*) FROM riders "
                        + "WHERE active_assignments + reserved_offers > capacity "
                        + "OR active_assignments < 0 "
                        + "OR reserved_offers < 0");
        int conflictingPendingOffers = count(jdbcTemplate,
                "SELECT COUNT(*) FROM ("
                        + "SELECT order_id FROM dispatch_offers "
                        + "WHERE status = 'PENDING' GROUP BY order_id HAVING COUNT(*) > 1"
                        + ") conflicts");
        int duplicatePendingOrderRiderPairs = count(jdbcTemplate,
                "SELECT COUNT(*) FROM ("
                        + "SELECT order_id, rider_id FROM dispatch_offers "
                        + "WHERE status = 'PENDING' GROUP BY order_id, rider_id HAVING COUNT(*) > 1"
                        + ") dup_pairs");
        int cancelledOrdersDispatched = count(jdbcTemplate,
                "SELECT COUNT(*) FROM orders o "
                        + "WHERE o.status = 'CANCELLED' AND ("
                        + "EXISTS (SELECT 1 FROM rider_assignments a WHERE a.order_id = o.id AND a.status = 'ACTIVE') "
                        + "OR EXISTS (SELECT 1 FROM dispatch_offers d WHERE d.order_id = o.id AND d.status = 'PENDING')"
                        + ")");
        int failedInvariants = duplicateActiveAssignments
                + riderCapacityViolations
                + conflictingPendingOffers
                + duplicatePendingOrderRiderPairs
                + cancelledOrdersDispatched;
        return new InvariantResult(
                duplicateActiveAssignments,
                riderCapacityViolations,
                conflictingPendingOffers,
                duplicatePendingOrderRiderPairs,
                cancelledOrdersDispatched,
                failedInvariants);
    }

    public static InvariantResult verifySnapshot(
            List<ActiveAssignmentRow> activeAssignments,
            List<RiderCapacityRow> riders,
            List<PendingOfferRow> pendingOffers,
            Set<UUID> cancelledOrderIds) {
        Map<UUID, Integer> activeByOrder = new HashMap<>();
        for (ActiveAssignmentRow row : activeAssignments) {
            activeByOrder.merge(row.orderId(), 1, Integer::sum);
        }
        int duplicateActiveAssignments = (int) activeByOrder.values().stream().filter(c -> c > 1).count();

        int riderCapacityViolations = 0;
        for (RiderCapacityRow rider : riders) {
            if (rider.activeAssignments() < 0
                    || rider.reservedOffers() < 0
                    || rider.activeAssignments() + rider.reservedOffers() > rider.capacity()) {
                riderCapacityViolations++;
            }
        }

        Map<UUID, Integer> pendingByOrder = new HashMap<>();
        Set<String> seenOrderRider = new HashSet<>();
        int duplicatePendingOrderRiderPairs = 0;
        int cancelledOrdersDispatched = 0;
        Set<UUID> flaggedCancelled = new HashSet<>();
        for (PendingOfferRow offer : pendingOffers) {
            pendingByOrder.merge(offer.orderId(), 1, Integer::sum);
            if (!seenOrderRider.add(offer.orderId() + ":" + offer.riderId())) {
                duplicatePendingOrderRiderPairs++;
            }
            if (cancelledOrderIds.contains(offer.orderId()) && flaggedCancelled.add(offer.orderId())) {
                cancelledOrdersDispatched++;
            }
        }
        for (ActiveAssignmentRow row : activeAssignments) {
            if (cancelledOrderIds.contains(row.orderId()) && flaggedCancelled.add(row.orderId())) {
                cancelledOrdersDispatched++;
            }
        }
        int conflictingPendingOffers = (int) pendingByOrder.values().stream().filter(c -> c > 1).count();
        int failedInvariants = duplicateActiveAssignments
                + riderCapacityViolations
                + conflictingPendingOffers
                + duplicatePendingOrderRiderPairs
                + cancelledOrdersDispatched;
        return new InvariantResult(
                duplicateActiveAssignments,
                riderCapacityViolations,
                conflictingPendingOffers,
                duplicatePendingOrderRiderPairs,
                cancelledOrdersDispatched,
                failedInvariants);
    }

    public static OrderStateSnapshot snapshotOrderStates(JdbcTemplate jdbcTemplate) {
        int ordersCreated = count(jdbcTemplate, "SELECT COUNT(*) FROM orders");
        int readyPaidOrders = count(jdbcTemplate,
                "SELECT COUNT(*) FROM orders WHERE status = 'READY' AND payment_status = 'SUCCEEDED'");
        int ordersWithoutOffers = count(jdbcTemplate,
                "SELECT COUNT(*) FROM orders o "
                        + "WHERE NOT EXISTS (SELECT 1 FROM dispatch_offers d WHERE d.order_id = o.id)");
        int pendingOffers = count(jdbcTemplate,
                "SELECT COUNT(*) FROM dispatch_offers WHERE status = 'PENDING'");
        int activeAssignments = count(jdbcTemplate,
                "SELECT COUNT(*) FROM rider_assignments WHERE status = 'ACTIVE'");
        int deliveredOrders = count(jdbcTemplate,
                "SELECT COUNT(*) FROM orders WHERE status = 'DELIVERED'");
        int cancelledOrders = count(jdbcTemplate,
                "SELECT COUNT(*) FROM orders WHERE status = 'CANCELLED'");
        int remainingUndispatchedOrders = count(jdbcTemplate,
                "SELECT COUNT(*) FROM orders o "
                        + "WHERE o.status = 'READY' AND o.payment_status = 'SUCCEEDED' "
                        + "AND NOT EXISTS (SELECT 1 FROM rider_assignments a WHERE a.order_id = o.id AND a.status = 'ACTIVE') "
                        + "AND NOT EXISTS (SELECT 1 FROM dispatch_offers d WHERE d.order_id = o.id AND d.status = 'PENDING')");
        return new OrderStateSnapshot(
                ordersCreated,
                readyPaidOrders,
                ordersWithoutOffers,
                pendingOffers,
                activeAssignments,
                deliveredOrders,
                cancelledOrders,
                remainingUndispatchedOrders);
    }

    private static int count(JdbcTemplate jdbcTemplate, String sql) {
        Integer result = jdbcTemplate.queryForObject(sql, Integer.class);
        return result == null ? 0 : result;
    }

    public record OrderStateSnapshot(
            int ordersCreated,
            int readyPaidOrders,
            int ordersWithoutOffers,
            int pendingOffers,
            int activeAssignments,
            int deliveredOrders,
            int cancelledOrders,
            int remainingUndispatchedOrders) {
    }

    public record ActiveAssignmentRow(UUID orderId, UUID riderId) {
    }

    public record RiderCapacityRow(UUID riderId, int capacity, int activeAssignments, int reservedOffers) {
    }

    public record PendingOfferRow(UUID orderId, UUID riderId) {
    }

    public record InvariantResult(
            int duplicateActiveAssignments,
            int riderCapacityViolations,
            int conflictingPendingOffers,
            int duplicatePendingOrderRiderPairs,
            int cancelledOrdersDispatched,
            int failedInvariants) {

        public boolean passed() {
            return failedInvariants == 0;
        }
    }
}
