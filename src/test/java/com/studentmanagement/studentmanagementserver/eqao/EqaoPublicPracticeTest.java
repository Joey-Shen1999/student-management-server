package com.studentmanagement.studentmanagementserver.eqao;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.studentmanagement.studentmanagementserver.domain.enums.UserRole;
import com.studentmanagement.studentmanagementserver.domain.user.User;
import com.studentmanagement.studentmanagementserver.domain.student.Student;
import com.studentmanagement.studentmanagementserver.repo.StudentRepository;
import com.studentmanagement.studentmanagementserver.service.AuthSessionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EqaoPublicPracticeTest {
    private final AuthSessionService auth = mock(AuthSessionService.class);
    private final StudentRepository students = mock(StudentRepository.class);
    private final MockHttpServletRequest first = new MockHttpServletRequest();
    private final MockHttpServletRequest second = new MockHttpServletRequest();
    private final MockHttpServletRequest teacher = new MockHttpServletRequest();
    private final MockHttpServletRequest otherTeacher = new MockHttpServletRequest();
    private final MockHttpServletRequest unlinked = new MockHttpServletRequest();
    private EmbeddedDatabase database;
    private JdbcTemplate db;
    private EqaoController api;
    private long practice;

    @BeforeEach
    void setup() throws Exception {
        database = new EmbeddedDatabaseBuilder().setType(EmbeddedDatabaseType.H2).generateUniqueName(true).build();
        db = new JdbcTemplate(database);
        db.execute("CREATE TABLE students(id BIGINT PRIMARY KEY, teacher_id BIGINT, first_name VARCHAR(40), last_name VARCHAR(40))");
        db.execute("CREATE TABLE teachers(id BIGINT PRIMARY KEY, user_id BIGINT)");
        db.execute("CREATE TABLE teacher_student(teacher_id BIGINT, student_id BIGINT, status VARCHAR(20))");
        ResourceDatabasePopulator migrations = new ResourceDatabasePopulator();
        for (String name : new String[]{"01__eqao_mock", "02__eqao_timing_and_audit",
                "03__eqao_assignment_archiving", "04__eqao_session_boundary", "05__eqao_public_practice"}) {
            migrations.addScript(new ClassPathResource("db/migration/V20261216_" + name + ".sql"));
        }
        migrations.execute(database);
        api = new EqaoController(db, auth, students, new EqaoBank(), new ObjectMapper());
        db.update("INSERT INTO teachers VALUES (10,110),(20,120)");
        db.update("INSERT INTO students VALUES (1,10,'A','Demo'),(2,20,'B','Demo'),(3,NULL,'C','Demo')");
        user(teacher, 110, UserRole.TEACHER);
        user(otherTeacher, 120, UserRole.TEACHER);
        student(first, 101, 1);
        student(second, 102, 2);
        student(unlinked, 103, 3);
        practice = db.queryForObject("SELECT id FROM eqao_assignment WHERE public_exam_code='mth1w-mock01-v1'", Long.class);
    }

    @AfterEach
    void shutdown() {
        if (database != null) database.shutdown();
    }

    @Test
    void studentsCanSeeAndStartThePracticeWithoutPriorAssignment() {
        assertEquals(1, ((List<?>) api.overview(first).get("assignments")).size());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM eqao_enrollment", Integer.class));
        assertEquals(api.start(practice, first), api.start(practice, first));
        assertNotEquals(api.start(practice, first), api.start(practice, unlinked));
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM eqao_enrollment", Integer.class));
        assertEquals(108, db.queryForObject("SELECT COUNT(*) FROM eqao_attempt_item", Integer.class));
    }

    @Test
    void educatorsOnlySeeTheirStudentsEvenWhenEveryoneUsesTheSameAssessment() {
        long own = attempt(first);
        long other = attempt(second);
        long unassigned = attempt(unlinked);
        assertEquals(1, ((List<?>) api.dashboard(practice, teacher).get("students")).size());
        assertEquals(1, ((List<?>) api.dashboard(practice, teacher).get("attempts")).size());
        assertEquals(54, api.report(own, teacher).size());
        assertEquals(110L, db.queryForObject("SELECT teacher_user_id FROM eqao_teacher_audit", Long.class));
        assertNotFound(() -> api.report(other, teacher));
        assertNotFound(() -> api.report(unassigned, teacher));
        assertNotFound(() -> api.report(own, otherTeacher));
        assertNotFound(() -> api.export(practice, other, false, teacher));
        String rows = api.export(practice, null, false, teacher).getBody();
        assertNotNull(rows);
        assertEquals(55, rows.split("\\r\\n").length);
    }

    private long attempt(MockHttpServletRequest request) {
        return ((Number) api.start(practice, request).get("id")).longValue();
    }

    private void student(MockHttpServletRequest request, long userId, long studentId) {
        user(request, userId, UserRole.STUDENT);
        Student student = mock(Student.class);
        when(student.getId()).thenReturn(studentId);
        when(students.findByUser_Id(userId)).thenReturn(Optional.of(student));
    }

    private void user(MockHttpServletRequest request, long id, UserRole role) {
        User user = new User("user" + id, "test", role);
        ReflectionTestUtils.setField(user, "id", id);
        when(auth.requireAuthenticatedUser(request)).thenReturn(user);
    }

    private static void assertNotFound(Runnable operation) {
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class, operation::run).getStatus());
    }
}
