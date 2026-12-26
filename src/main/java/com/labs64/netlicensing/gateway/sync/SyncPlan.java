package com.labs64.netlicensing.gateway.sync;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import com.labs64.netlicensing.gateway.ledger.UnitState;

/** What to do so that a customer has as many active units as owed. */
final class SyncPlan {

    sealed interface Action {

        record Create(int n) implements Action {
        }

        record Deactivate(int n) implements Action {
        }
    }

    private SyncPlan() {
    }

    /**
     * Finishes deactivations that may have been carried out already, then creates the lowest units first or deactivates
     * the highest first. A unit that was ever created is not created again, so there can be fewer than owed.
     *
     * @param units those ever created, by number from 1
     */
    static List<Action> of(final int bought, final int owed, final Map<Integer, UnitState> units) {
        final List<Integer> active = highestFirst(units, UnitState.ACTIVE);
        final List<Action> actions = new ArrayList<>();
        highestFirst(units, UnitState.DEACTIVATING).forEach(n -> actions.add(new Action.Deactivate(n)));
        int missing = owed - active.size();
        for (int n = 1; n <= bought && missing > 0; n++) {
            if (!units.containsKey(n)) {
                actions.add(new Action.Create(n));
                missing--;
            }
        }
        for (int i = 0; i < active.size() - owed; i++) {
            actions.add(new Action.Deactivate(active.get(i)));
        }
        return actions;
    }

    private static List<Integer> highestFirst(final Map<Integer, UnitState> units, final UnitState state) {
        return units.keySet().stream().filter(n -> units.get(n) == state).sorted(Comparator.reverseOrder()).toList();
    }
}
