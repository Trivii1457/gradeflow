package com.autograder.identity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "organizations")
public class Organization {
    @Id private UUID id;
    @Column(nullable = false) private String name;
    @Column(nullable = false, unique = true, length = 40) private String slug;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private Plan plan;
    @Enumerated(EnumType.STRING) @Column(name = "requested_plan", length = 20) private Plan requestedPlan;
    @Column(name = "teacher_code", nullable = false, length = 12) private String teacherCode;
    @Column(nullable = false) private boolean active;
    @Column(name = "created_at", nullable = false) private Instant createdAt;

    protected Organization() { }

    public Organization(UUID id, String name, String slug, Plan plan, Plan requestedPlan, String teacherCode,
                        Instant createdAt) {
        this.id = id;
        this.name = name;
        this.slug = slug;
        this.plan = plan;
        this.requestedPlan = requestedPlan;
        this.teacherCode = teacherCode;
        this.active = true;
        this.createdAt = createdAt;
    }

    public UUID getId() { return id; }
    public String getName() { return name; }
    public String getSlug() { return slug; }
    public Plan getPlan() { return plan; }
    public Plan getRequestedPlan() { return requestedPlan; }
    public String getTeacherCode() { return teacherCode; }
    public boolean isActive() { return active; }
    public Instant getCreatedAt() { return createdAt; }

    /** Applies a plan and drops any pending request. */
    public void setPlan(Plan plan) {
        this.plan = plan;
        this.requestedPlan = null;
    }

    /** Requesting the current plan withdraws the request. */
    public void requestPlan(Plan plan) { this.requestedPlan = plan == this.plan ? null : plan; }
    public void setTeacherCode(String teacherCode) { this.teacherCode = teacherCode; }
    public void setActive(boolean active) { this.active = active; }
}
