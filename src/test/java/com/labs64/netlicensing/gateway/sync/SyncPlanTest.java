package com.labs64.netlicensing.gateway.sync;

import static com.labs64.netlicensing.gateway.ledger.UnitState.ACTIVE;
import static com.labs64.netlicensing.gateway.ledger.UnitState.DEACTIVATING;
import static com.labs64.netlicensing.gateway.ledger.UnitState.INACTIVE;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

import com.labs64.netlicensing.gateway.sync.SyncPlan.Action.Create;
import com.labs64.netlicensing.gateway.sync.SyncPlan.Action.Deactivate;

class SyncPlanTest {

    @Test
    void createsWhatIsOwedFromTheLowestNumber() {
        assertThat(SyncPlan.of(3, 3, Map.of())).containsExactly(new Create(1), new Create(2), new Create(3));
        assertThat(SyncPlan.of(3, 2, Map.of())).containsExactly(new Create(1), new Create(2));
    }

    @Test
    void deactivatesFromTheHighestActiveNumber() {
        assertThat(SyncPlan.of(3, 2, Map.of(1, ACTIVE, 2, ACTIVE, 3, ACTIVE))).containsExactly(new Deactivate(3));
        assertThat(SyncPlan.of(3, 0, Map.of(1, ACTIVE, 2, ACTIVE, 3, INACTIVE)))
                .containsExactly(new Deactivate(2), new Deactivate(1));
    }

    @Test
    void finishesDeactivationsFirstWhateverIsOwed() {
        assertThat(SyncPlan.of(4, 3, Map.of(1, ACTIVE, 2, ACTIVE, 3, DEACTIVATING)))
                .containsExactly(new Deactivate(3), new Create(4));
        assertThat(SyncPlan.of(3, 1, Map.of(1, ACTIVE, 2, ACTIVE, 3, DEACTIVATING)))
                .containsExactly(new Deactivate(3), new Deactivate(2));
    }

    @Test
    void neverCreatesAUnitAgain() {
        assertThat(SyncPlan.of(3, 2, Map.of(1, ACTIVE, 2, INACTIVE))).containsExactly(new Create(3));
        assertThat(SyncPlan.of(2, 2, Map.of(1, ACTIVE, 2, INACTIVE))).isEmpty();
    }

    @Test
    void createsNothingThatIsNotOwed() {
        assertThat(SyncPlan.of(3, 0, Map.of())).isEmpty();
        assertThat(SyncPlan.of(3, 2, Map.of(1, ACTIVE, 2, ACTIVE))).isEmpty();
    }
}
