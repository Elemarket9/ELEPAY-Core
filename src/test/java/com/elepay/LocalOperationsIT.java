package com.elepay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.common.ApiException;
import com.elepay.operations.ConsumerComplaints;
import com.elepay.operations.DeviceEvents;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

@Transactional
class LocalOperationsIT extends PostgresTestBase {
    @Autowired ConsumerComplaints complaints;
    @Autowired DeviceEvents events;
    @Autowired JdbcClient db;

    @Test
    void resolvedComplaintRejectsAnInvalidTransition() {
        var complaint = complaints.open(null, "ops", "SERVICE_ERROR", "Service interrupted", "ops");
        assertThat(complaint.status()).isEqualTo("OPENED");
        complaints.transition(complaint.id(), "RESOLVED", "Restored", "ops");
        assertThatThrownBy(() -> complaints.transition(complaint.id(), "OPENED", null, "ops"))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void reopenedComplaintIsStoredLocally() {
        var complaint = complaints.open(null, "ops", "SERVICE_ERROR", "Service interrupted", "ops");
        complaints.transition(complaint.id(), "RESOLVED", "Restored", "ops");
        complaints.transition(complaint.id(), "REOPENED", null, "ops");
        assertThat(db.sql("SELECT status FROM consumer_complaint WHERE id = :id")
                .param("id", complaint.id()).query(String.class).single()).isEqualTo("REOPENED");
    }

    @Test
    void deviceEventsAreAvailableLocally() {
        var event = events.record(null, null, "device-1", "OPERATIONAL", "ONLINE", "Ready", null);
        assertThat(db.sql("SELECT status FROM device_event WHERE id = :id")
                .param("id", event.id()).query(String.class).single()).isEqualTo("ONLINE");
    }
}
