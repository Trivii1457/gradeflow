package com.autograder.assignments;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import com.autograder.shared.contracts.Criterion;
import com.autograder.shared.contracts.TestCase;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.hibernate.annotations.DynamicUpdate;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@DynamicUpdate
@Table(name = "assignments")
public class Assignment {

    @Id
    private UUID id;

    @Column(name = "organization_id", nullable = false)
    private UUID organizationId;

    @Column(nullable = false)
    private String title;

    @Column(columnDefinition = "text")
    private String description;

    @Column(name = "course_id")
    private UUID courseId;

    @Column(nullable = false)
    private String language;

    @Column(name = "due_date")
    private Instant dueDate;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "test_cases", nullable = false)
    private List<TestCase> testCases = new ArrayList<>();

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false)
    private List<Criterion> rubric = new ArrayList<>();

    @Column(name = "tests_weight", nullable = false)
    private int testsWeight = 70;

    protected Assignment() {
    }

    public Assignment(UUID id, UUID organizationId, UUID courseId, String title, String description, String language,
                      Instant dueDate, Instant createdAt) {
        this.id = id;
        this.organizationId = organizationId;
        this.courseId = courseId;
        this.title = title;
        this.description = description;
        this.language = language;
        this.dueDate = dueDate;
        this.createdAt = createdAt;
    }

    public UUID getId() {
        return id;
    }

    public UUID getOrganizationId() {
        return organizationId;
    }

    public String getName() {
        return title;
    }

    public String getTitle() {
        return title;
    }

    public String getDescription() {
        return description;
    }

    public UUID getCourseId() {
        return courseId;
    }

    public String getLanguage() {
        return language;
    }

    public Instant getDueDate() {
        return dueDate;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public List<TestCase> getTestCases() {
        return testCases;
    }

    public List<Criterion> getRubric() {
        return rubric;
    }

    public int getTestsWeight() {
        return testsWeight;
    }

    public boolean isReady() {
        return !testCases.isEmpty() && !rubric.isEmpty();
    }

    void setTestCases(List<TestCase> testCases) {
        this.testCases = new ArrayList<>(testCases);
    }

    void setRubric(List<Criterion> rubric) {
        this.rubric = new ArrayList<>(rubric);
    }

    void setTestsWeight(int testsWeight) {
        this.testsWeight = testsWeight;
    }
}
