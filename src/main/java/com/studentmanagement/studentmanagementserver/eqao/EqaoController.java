package com.studentmanagement.studentmanagementserver.eqao;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.studentmanagement.studentmanagementserver.domain.enums.UserRole;
import com.studentmanagement.studentmanagementserver.domain.user.User;
import com.studentmanagement.studentmanagementserver.repo.StudentRepository;
import com.studentmanagement.studentmanagementserver.service.AuthSessionService;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import javax.servlet.http.HttpServletRequest;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

import static com.studentmanagement.studentmanagementserver.eqao.EqaoBank.map;

@RestController
@RequestMapping("/api/eqao")
public class EqaoController {
    private static final String TEACHER_STUDENT = "EXISTS (SELECT 1 FROM teachers t WHERE t.user_id=?"
            + " AND (s.teacher_id=t.id OR EXISTS (SELECT 1 FROM teacher_student ts"
            + " WHERE ts.teacher_id=t.id AND ts.student_id=s.id AND ts.status='ACTIVE')))";
    private final JdbcTemplate db;
    private final AuthSessionService auth;
    private final StudentRepository students;
    private final EqaoBank bank;
    private final ObjectMapper json;

    public EqaoController(JdbcTemplate db, AuthSessionService auth, StudentRepository students,
                          EqaoBank bank, ObjectMapper json) {
        this.db = db;
        this.auth = auth;
        this.students = students;
        this.bank = bank;
        this.json = json;
    }

    @GetMapping
    public Map<String, Object> overview(HttpServletRequest request) {
        User user = auth.requireAuthenticatedUser(request);
        if (user.getRole() == UserRole.STUDENT) {
            long id = student(user);
            return map("role", "STUDENT", "assignments", db.queryForList(
                    "SELECT a.id,a.title,a.mode,a.minutes,a.public_exam_code FROM eqao_assignment a"
                            + " LEFT JOIN eqao_enrollment e ON e.assignment_id=a.id AND e.student_id=?"
                            + " WHERE a.archived_at IS NULL AND (a.public_exam_code IS NOT NULL OR e.student_id IS NOT NULL)"
                            + " ORDER BY CASE WHEN a.public_exam_code IS NOT NULL THEN 0 ELSE 1 END,a.id DESC", id),
                    "attempts", db.queryForList("SELECT x.id,x.assignment_id,x.stage,x.source_attempt_id,x.finished_at"
                            + " FROM eqao_attempt x JOIN eqao_assignment a ON a.id=x.assignment_id"
                            + " WHERE x.student_id=? AND a.archived_at IS NULL ORDER BY x.id DESC", id));
        }
        teacher(user);
        String scope = user.getRole() == UserRole.ADMIN ? "" : " WHERE " + TEACHER_STUDENT;
        Object[] arguments = user.getRole() == UserRole.ADMIN ? new Object[0] : new Object[]{user.getId()};
        return map("role", user.getRole().name(), "assignments", db.queryForList(
                "SELECT * FROM eqao_assignment WHERE archived_at IS NULL AND (teacher_user_id=? OR public_exam_code IS NOT NULL)"
                        + " ORDER BY CASE WHEN public_exam_code IS NOT NULL THEN 0 ELSE 1 END,id DESC", user.getId()),
                "students", db.queryForList("SELECT s.id,s.first_name,s.last_name FROM students s"
                        + scope + " ORDER BY s.last_name,s.first_name", arguments));
    }

    @PostMapping("/assignments")
    @Transactional
    public Map<String, Object> create(@RequestBody JsonNode payload, HttpServletRequest request) {
        User user = auth.requireAuthenticatedUser(request);
        teacher(user);
        String title = payload.path("title").asText("").trim();
        String mode = payload.path("mode").asText("PRACTICE");
        int minutes = payload.path("minutes").asInt(60);
        int maxAttempts = payload.path("maxAttempts").asInt(1);
        String accommodations = payload.path("accommodations").asText("");
        Timestamp opens = timestamp(payload.path("opensAt").asText(""));
        Timestamp closes = timestamp(payload.path("closesAt").asText(""));
        JsonNode selected = payload.path("students");
        if (title.isEmpty() || title.length() > 120 || !Arrays.asList("PRACTICE", "OFFICIAL_SIMULATION").contains(mode)
                || minutes < 1 || minutes > 300 || maxAttempts < 1 || maxAttempts > 20 || accommodations.length() > 1000
                || !selected.isArray() || selected.isEmpty() || selected.size() > 500
                || (opens != null && closes != null && !opens.before(closes))) {
            throw error(HttpStatus.BAD_REQUEST, "Review the assignment settings and select students.");
        }
        Set<Long> ids = new LinkedHashSet<>();
        for (JsonNode entry : selected) {
            if (!entry.isIntegralNumber() || !entry.canConvertToLong()) throw error(HttpStatus.BAD_REQUEST, "Invalid student ID.");
            long id = entry.asLong();
            if (user.getRole() == UserRole.ADMIN) {
                if (!students.existsById(id)) throw error(HttpStatus.NOT_FOUND, "Student not found.");
            } else {
                row("SELECT s.id FROM students s WHERE " + TEACHER_STUDENT + " AND s.id=?", user.getId(), id);
            }
            ids.add(id);
        }
        long assignment = insert("INSERT INTO eqao_assignment(teacher_user_id,title,mode,opens_at,closes_at,minutes,max_attempts,accommodations)"
                + " VALUES(?,?,?,?,?,?,?,?)", user.getId(), title, mode, opens, closes, minutes, maxAttempts, accommodations);
        for (long id : ids) db.update("INSERT INTO eqao_enrollment(assignment_id,student_id) VALUES(?,?)", assignment, id);
        return map("id", assignment);
    }

    @PostMapping("/assignments/{assignment}/start")
    @Transactional
    public Map<String, Object> start(@PathVariable long assignment, HttpServletRequest request) {
        long id = student(auth.requireAuthenticatedUser(request));
        Map<String, Object> settings = row("SELECT * FROM eqao_assignment WHERE id=? AND archived_at IS NULL", assignment);
        if (settings.get("public_exam_code") != null) {
            // Lock the student's row so simultaneous first visits create one enrollment.
            row("SELECT id FROM students WHERE id=? FOR UPDATE", id);
            Boolean enrolled = db.queryForObject("SELECT EXISTS (SELECT 1 FROM eqao_enrollment WHERE assignment_id=? AND student_id=?)",
                    Boolean.class, assignment, id);
            if (!Boolean.TRUE.equals(enrolled)) {
                db.update("INSERT INTO eqao_enrollment(assignment_id,student_id) VALUES(?,?)", assignment, id);
            }
        }
        row("SELECT * FROM eqao_enrollment WHERE assignment_id=? AND student_id=? FOR UPDATE", assignment, id);
        List<Map<String, Object>> active = db.queryForList("SELECT id FROM eqao_attempt WHERE assignment_id=? AND student_id=?"
                + " AND source_attempt_id IS NULL AND finished_at IS NULL", assignment, id);
        if (!active.isEmpty()) return map("id", active.get(0).get("id"));
        checkAvailability(settings);
        Integer count = db.queryForObject("SELECT COUNT(*) FROM eqao_attempt WHERE assignment_id=? AND student_id=? AND source_attempt_id IS NULL",
                Integer.class, assignment, id);
        if (count != null && count >= ((Number) settings.get("max_attempts")).intValue()) {
            throw error(HttpStatus.CONFLICT, "No exam attempts remaining.");
        }
        return map("id", newAttempt(assignment, id, (String) settings.get("mode"), null, new ArrayList<>(bank.items.keySet())));
    }

    @GetMapping("/attempts/{attempt}")
    @Transactional
    public Map<String, Object> attempt(@PathVariable long attempt, HttpServletRequest request) {
        Map<String, Object> state = studentAttempt(attempt, request, true);
        boolean done = state.get("finished_at") != null;
        boolean sessionBPending = Boolean.TRUE.equals(state.get("session_b_pending"));
        int activeStage = ((Number) state.get("stage")).intValue();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> record : attemptItems(attempt)) {
            int stage = ((Number) record.get("stage")).intValue();
            if (done || sessionBPending || stage > activeStage) continue;
            EqaoBank.Item item = bank.items.get(record.get("question_id"));
            Map<String, Object> view = item.studentView();
            boolean submitted = record.get("submitted_at") != null;
            boolean locked = submitted || stage < activeStage;
            Object answer = submitted ? record.get("original_answer") : locked ? null : record.get("draft");
            view.putAll(map("stage", stage, "locked", locked, "flagged", record.get("flagged"), "revision", record.get("revision"),
                    "submitted", submitted, "answer", read(answer)));
            if (practice(state) && submitted) view.put("correct", record.get("is_correct"));
            items.add(view);
        }
        Map<String, Object> result = map("id", attempt, "mode", state.get("mode"), "stage", state.get("stage"),
                "finished", done, "sessionBPending", sessionBPending, "items", items, "specialized", state.get("source_attempt_id") != null,
                "minutes", state.get("minutes"), "stageStartedAt", ((Timestamp) state.get("stage_started_at")).toInstant().toString(),
                "accommodations", state.get("accommodations"));
        if (done) { Map<String, Object> summary = score(attempt); summary.remove("experimentalAnswered"); result.put("score", summary); }
        return result;
    }

    @PostMapping("/attempts/{attempt}/questions/{question}/view")
    @Transactional
    public Map<String, Object> viewed(@PathVariable long attempt, @PathVariable String question, HttpServletRequest request) {
        Map<String, Object> state = studentAttempt(attempt, request, true);
        Map<String, Object> item = itemRow(attempt, question);
        requireOpenStage(state, item);
        if (item.get("submitted_at") == null) {
            db.update("UPDATE eqao_attempt_item SET last_seen=NULL WHERE attempt_id=? AND question_id<>? AND last_seen IS NOT NULL", attempt, question);
            recordInteraction(attempt, question, item);
        }
        return map("ok", true);
    }

    @PutMapping("/attempts/{attempt}/questions/{question}/draft")
    @Transactional
    public Map<String, Object> draft(@PathVariable long attempt, @PathVariable String question, @RequestBody JsonNode payload,
                                    HttpServletRequest request) {
        Map<String, Object> state = studentAttempt(attempt, request, true);
        Map<String, Object> item = itemRow(attempt, question);
        requireOpenStage(state, item);
        if (item.get("submitted_at") != null) throw error(HttpStatus.CONFLICT, "This answer is locked.");
        int revision = ((Number) item.get("revision")).intValue();
        JsonNode answer = payload.path("answer");
        String encoded = answer.isMissingNode() || answer.isNull() ? null : answer.toString();
        if (encoded != null && encoded.length() > 2000) throw error(HttpStatus.BAD_REQUEST, "Draft is too long.");
        boolean flagged = payload.path("flagged").asBoolean();
        if (payload.path("revision").asInt(-1) != revision) {
            if (Objects.equals(encoded, item.get("draft")) && Objects.equals(flagged, item.get("flagged"))) return map("revision", revision);
            throw error(HttpStatus.CONFLICT, "Draft changed in another window. Reopen this attempt.");
        }
        db.update("UPDATE eqao_attempt_item SET draft=?,flagged=?,revision=revision+1"
                + " WHERE attempt_id=? AND question_id=?", encoded, flagged, attempt, question);
        recordInteraction(attempt, question, item);
        return map("revision", revision + 1);
    }

    @PostMapping("/attempts/{attempt}/questions/{question}/submit")
    @Transactional
    public Map<String, Object> submit(@PathVariable long attempt, @PathVariable String question, @RequestBody JsonNode payload,
                                     HttpServletRequest request) {
        Map<String, Object> state = studentAttempt(attempt, request, true);
        Map<String, Object> stored = itemRow(attempt, question);
        requireOpenStage(state, stored);
        EqaoBank.Item item = bank.items.get(question);
        Object answer;
        try {
            answer = item.normalize(payload.get("answer"));
        } catch (IllegalArgumentException invalid) {
            throw error(HttpStatus.BAD_REQUEST, invalid.getMessage());
        }
        Map<String, Object> result = map("locked", true);
        if (stored.get("submitted_at") != null) {
            if (!json.valueToTree(answer).equals(read(stored.get("original_answer")))) {
                throw error(HttpStatus.CONFLICT, "This answer was already submitted and cannot be changed.");
            }
            if (practice(state)) result.put("correct", stored.get("is_correct"));
            return result;
        }

        boolean correct = item.correct(answer);
        int seconds = activeSeconds(stored);
        db.update("INSERT INTO eqao_response(attempt_id,question_id,question_version,student_id,exam_id,original_answer,correct_answer,is_correct,"
                        + "time_spent_seconds,strand,expectation,possible_misconception,question_snapshot) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                attempt, question, stored.get("question_version"), state.get("student_id"), state.get("exam_id"),
                json.valueToTree(answer).toString(), json.valueToTree(item.key).toString(), correct, seconds,
                item.expectation.substring(0, 1), item.expectation, correct ? null : "Possible difficulty with this reasoning: " + item.explanation,
                json.valueToTree(item.teacherView()).toString());
        if (practice(state)) result.put("correct", correct);
        return result;
    }

    @PutMapping("/attempts/{attempt}/questions/{question}/submitted-flag")
    @Transactional
    public Map<String, Object> submittedFlag(@PathVariable long attempt, @PathVariable String question,
                                             @RequestBody JsonNode payload, HttpServletRequest request) {
        Map<String, Object> state = studentAttempt(attempt, request, true);
        Map<String, Object> item = itemRow(attempt, question);
        requireOpenStage(state, item);
        if (item.get("submitted_at") == null) throw error(HttpStatus.CONFLICT, "Save the flag with the draft.");
        if (!payload.path("flagged").isBoolean()) throw error(HttpStatus.BAD_REQUEST, "A flag value is required.");
        boolean flagged = payload.get("flagged").asBoolean();
        db.update("UPDATE eqao_attempt_item SET flagged=? WHERE attempt_id=? AND question_id=?", flagged, attempt, question);
        return map("flagged", flagged);
    }

    @PostMapping("/attempts/{attempt}/start-session-b")
    @Transactional
    public Map<String, Object> startSessionB(@PathVariable long attempt, HttpServletRequest request) {
        Map<String, Object> state = studentAttempt(attempt, request, true);
        if (((Number) state.get("stage")).intValue() < 3 || state.get("source_attempt_id") != null) {
            throw error(HttpStatus.CONFLICT, "Submit Session A before opening Session B.");
        }
        if (Boolean.TRUE.equals(state.get("session_b_pending"))) {
            db.update("UPDATE eqao_attempt SET session_b_pending=FALSE,stage_started_at=CURRENT_TIMESTAMP WHERE id=?", attempt);
        }
        return attempt(attempt, request);
    }

    @PostMapping("/attempts/{attempt}/finish-stage/{stage}")
    @Transactional
    public Map<String, Object> finishStage(@PathVariable long attempt, @PathVariable int stage, HttpServletRequest request) {
        Map<String, Object> state = studentAttempt(attempt, request, true);
        int current = ((Number) state.get("stage")).intValue();
        if (stage > current || stage < 1) throw error(HttpStatus.CONFLICT, "This stage is not available.");
        if (stage == current && Boolean.TRUE.equals(state.get("session_b_pending"))) {
            throw error(HttpStatus.CONFLICT, "Start Session B before submitting its first stage.");
        }
        if (stage == current && state.get("finished_at") == null) {
            if (stage == 4 || state.get("source_attempt_id") != null) {
                db.update("UPDATE eqao_attempt SET finished_at=CURRENT_TIMESTAMP WHERE id=?", attempt);
            } else if (stage == 2) {
                db.update("UPDATE eqao_attempt SET stage=stage+1,session_b_pending=TRUE WHERE id=?", attempt);
            } else {
                db.update("UPDATE eqao_attempt SET stage=stage+1 WHERE id=?", attempt);
            }
        }
        return attempt(attempt, request);
    }

    @GetMapping("/bank")
    public List<Map<String, Object>> preview(HttpServletRequest request) {
        teacher(auth.requireAuthenticatedUser(request));
        return bank.items.values().stream().map(EqaoBank.Item::teacherView).collect(Collectors.toList());
    }

    @GetMapping("/assignments/{assignment}/dashboard")
    public Map<String, Object> dashboard(@PathVariable long assignment, HttpServletRequest request) {
        User user = auth.requireAuthenticatedUser(request);
        Map<String, Object> settings = teacherAssignment(assignment, user);
        boolean scoped = settings.get("public_exam_code") != null && user.getRole() != UserRole.ADMIN;
        List<Map<String, Object>> roster = db.queryForList("SELECT s.id,s.first_name,s.last_name FROM students s"
                        + " JOIN eqao_enrollment e ON s.id=e.student_id WHERE e.assignment_id=?"
                        + (scoped ? " AND " + TEACHER_STUDENT : "") + " ORDER BY s.last_name,s.first_name",
                scoped ? new Object[]{assignment, user.getId()} : new Object[]{assignment});
        List<Map<String, Object>> attempts = teacherAttempts(assignment, user, settings);
        Map<String, Map<String, Set<Long>>> selections = new LinkedHashMap<>();
        Map<String, List<Integer>> itemTimes = new LinkedHashMap<>();
        Map<String, Integer> missed = new LinkedHashMap<>();
        Map<String, int[]> expectationStats = new TreeMap<>();
        for (Map<String, Object> attempt : attempts) {
            long id = ((Number) attempt.get("id")).longValue();
            attempt.put("score", score(id));
            if (attempt.get("source_attempt_id") != null) continue;
            for (Map<String, Object> entry : attemptItems(id)) {
                if (entry.get("submitted_at") == null) continue;
                EqaoBank.Item item = bank.items.get(entry.get("question_id"));
                JsonNode answer = read(entry.get("original_answer"));
                long studentId = ((Number) attempt.get("student_id")).longValue();
                Map<String, Set<Long>> counts = selections.computeIfAbsent(item.id, key -> new TreeMap<>());
                if (answer.isArray()) answer.forEach(value -> counts.computeIfAbsent(value.asText(), key -> new HashSet<>()).add(studentId));
                if (answer.isTextual()) counts.computeIfAbsent(answer.asText(), key -> new HashSet<>()).add(studentId);
                if (answer.isObject()) answer.fields().forEachRemaining(field -> counts
                        .computeIfAbsent(field.getKey() + ": " + field.getValue().asText(), key -> new HashSet<>()).add(studentId));
                itemTimes.computeIfAbsent(item.id, key -> new ArrayList<>()).add(((Number) entry.get("time_spent_seconds")).intValue());
                if (!item.experimental && Boolean.FALSE.equals(entry.get("is_correct"))) missed.merge(item.id, 1, Integer::sum);
                if (!item.experimental) {
                    int[] stats = expectationStats.computeIfAbsent(item.expectation, key -> new int[2]);
                    stats[0]++;
                    if (Boolean.TRUE.equals(entry.get("is_correct"))) stats[1]++;
                }
            }
        }
        Map<String, Map<String, Integer>> optionCounts = new LinkedHashMap<>();
        selections.forEach((question, counts) -> {
            Map<String, Integer> values = new TreeMap<>();
            counts.forEach((option, studentIds) -> values.put(option, studentIds.size()));
            optionCounts.put(question, values);
        });
        List<Map<String, Object>> itemStats = new ArrayList<>();
        itemTimes.forEach((question, seconds) -> {
            Collections.sort(seconds);
            int middle = seconds.size() / 2;
            double median = (seconds.get(middle) + seconds.get((seconds.size() - 1) / 2)) / 2.0;
            itemStats.add(map("question", question, "experimental", bank.items.get(question).experimental,
                    "missed", missed.getOrDefault(question, 0), "medianSeconds", median));
        });
        itemStats.sort(Comparator.comparingInt(row -> -((Number) row.get("missed")).intValue()));
        return map("assignment", settings, "students", roster, "attempts", attempts,
                "optionCounts", optionCounts, "expectationStats", expectationStats, "itemStats", itemStats);
    }

    @GetMapping("/teacher/attempts/{attempt}")
    public List<Map<String, Object>> report(@PathVariable long attempt, HttpServletRequest request) {
        Map<String, Object> state = teacherAttempt(attempt, request);
        audit(state.get("viewer_id"), ((Number) state.get("assignment_id")).longValue(), attempt, "ATTEMPT_REPORT");
        return report(attempt);
    }

    @PostMapping("/teacher/attempts/{attempt}/practice")
    @Transactional
    public Map<String, Object> practiceFrom(@PathVariable long attempt, HttpServletRequest request) {
        Map<String, Object> source = teacherAttempt(attempt, request);
        if (source.get("archived_at") != null) throw error(HttpStatus.CONFLICT, "This assignment is archived.");
        List<String> missed = attemptItems(attempt).stream().filter(entry -> Boolean.FALSE.equals(entry.get("is_correct")))
                .map(entry -> (String) entry.get("question_id")).collect(Collectors.toList());
        if (missed.isEmpty()) throw error(HttpStatus.CONFLICT, "There are no submitted incorrect answers to practise.");
        return map("id", newAttempt(((Number) source.get("assignment_id")).longValue(), ((Number) source.get("student_id")).longValue(),
                "PRACTICE", attempt, missed));
    }

    @GetMapping(value = "/assignments/{assignment}/export", produces = "text/csv;charset=UTF-8")
    public ResponseEntity<String> export(@PathVariable long assignment, @RequestParam(required = false) Long attempt,
                                         @RequestParam(defaultValue = "false") boolean incorrectOnly, HttpServletRequest request) {
        User user = auth.requireAuthenticatedUser(request);
        Map<String, Object> settings = teacherAssignment(assignment, user);
        List<Long> ids;
        if (attempt == null) {
            ids = teacherAttempts(assignment, user, settings).stream()
                    .map(entry -> ((Number) entry.get("id")).longValue()).sorted().collect(Collectors.toList());
        } else {
            Map<String, Object> target = teacherAttempt(attempt, request);
            if (((Number) target.get("assignment_id")).longValue() != assignment) {
                throw error(HttpStatus.NOT_FOUND, "Attempt not found in this assessment.");
            }
            ids = Collections.singletonList(attempt);
        }
        audit(user.getId(), assignment, attempt, "CSV_EXPORT");
        List<String> fields = Arrays.asList("student_id", "exam_id", "attempt_id", "question_id", "question_version", "status",
                "original_answer", "correct_answer", "time_spent_seconds", "submitted_at", "strand", "expectation", "possible_misconception", "explanation");
        StringBuilder csv = new StringBuilder(String.join(",", fields)).append("\r\n");
        for (long id : ids) {
            for (Map<String, Object> record : report(id)) {
                if (incorrectOnly && !"Incorrect".equals(record.get("status"))) continue;
                csv.append(fields.stream().map(field -> csvCell(record.get(field))).collect(Collectors.joining(","))).append("\r\n");
            }
        }
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"eqao-report.csv\"").body(csv.toString());
    }

    static String csvCell(Object value) {
        String text = value == null ? "" : value.toString();
        if (text.trim().matches("(?s)^[=+@\\-].*") || text.startsWith("\t") || text.startsWith("\r")) text = "'" + text;
        return "\"" + text.replace("\"", "\"\"") + "\"";
    }

    private List<Map<String, Object>> report(long attempt) {
        Map<String, Object> state = row("SELECT * FROM eqao_attempt WHERE id=?", attempt);
        List<Map<String, Object>> result = attemptItems(attempt);
        for (Map<String, Object> record : result) {
            EqaoBank.Item item = bank.items.get(record.get("question_id"));
            record.remove("draft");
            Object snapshot = record.remove("question_snapshot");
            record.putAll(map("student_id", state.get("student_id"), "exam_id", state.get("exam_id"), "attempt_id", attempt,
                    "question", snapshot == null ? item.teacherView() : read(snapshot), "strand", item.expectation.substring(0, 1), "expectation", item.expectation,
                    "explanation", item.explanation, "status", record.get("submitted_at") == null ? "Unanswered"
                            : Boolean.TRUE.equals(record.get("is_correct")) ? "Correct" : "Incorrect",
                    "correct_answer", record.get("correct_answer") == null ? item.key : read(record.get("correct_answer")),
                    "original_answer", read(record.get("original_answer"))));
        }
        return result;
    }

    private Map<String, Object> score(long id) {
        int possible = 0, answered = 0, correct = 0, experimental = 0;
        Map<String, int[]> strands = new TreeMap<>();
        for (Map<String, Object> row : attemptItems(id)) {
            EqaoBank.Item item = bank.items.get(row.get("question_id"));
            boolean submitted = row.get("submitted_at") != null;
            boolean right = Boolean.TRUE.equals(row.get("is_correct"));
            if (item.experimental) {
                if (submitted) experimental++;
                continue;
            }
            int[] strand = strands.computeIfAbsent(item.expectation.substring(0, 1), key -> new int[3]);
            possible++;
            strand[2]++;
            if (submitted) { answered++; strand[1]++; }
            if (right) { correct++; strand[0]++; }
        }
        return map("correct", correct, "answered", answered, "possible", possible, "experimentalAnswered", experimental,
                "accuracy", answered == 0 ? 0 : Math.round(1000.0 * correct / answered) / 10.0,
                "percent", possible == 0 ? 0 : Math.round(1000.0 * correct / possible) / 10.0, "strands", strands);
    }

    private List<Map<String, Object>> attemptItems(long attempt) {
        return db.queryForList("SELECT i.*,r.original_answer,r.correct_answer,r.is_correct,r.time_spent_seconds,r.submitted_at,r.possible_misconception,r.question_snapshot"
                + " FROM eqao_attempt_item i LEFT JOIN eqao_response r ON i.attempt_id=r.attempt_id AND i.question_id=r.question_id"
                + " WHERE i.attempt_id=? ORDER BY i.ordinal", attempt);
    }

    private long newAttempt(long assignment, long student, String mode, Long source, List<String> questions) {
        long id = insert("INSERT INTO eqao_attempt(assignment_id,student_id,exam_id,mode,source_attempt_id) VALUES(?,?,?,?,?)",
                assignment, student, EqaoBank.VERSION, mode, source);
        int ordinal = 0;
        for (String question : questions) {
            db.update("INSERT INTO eqao_attempt_item(attempt_id,question_id,question_version,ordinal,stage) VALUES(?,?,?,?,?)",
                    id, question, EqaoBank.VERSION, ++ordinal, source == null ? bank.items.get(question).stage : 1);
        }
        return id;
    }

    private Map<String, Object> studentAttempt(long attempt, HttpServletRequest request, boolean lock) {
        long student = student(auth.requireAuthenticatedUser(request));
        Map<String, Object> state = row("SELECT x.* FROM eqao_attempt x JOIN eqao_assignment a ON x.assignment_id=a.id"
                + " WHERE x.id=? AND x.student_id=? AND a.archived_at IS NULL"
                + (lock ? " FOR UPDATE OF x" : ""), attempt, student);
        Map<String, Object> settings = row("SELECT minutes,accommodations FROM eqao_assignment WHERE id=?", state.get("assignment_id"));
        state.putAll(settings);
        return state;
    }

    private Map<String, Object> teacherAttempt(long attempt, HttpServletRequest request) {
        User user = auth.requireAuthenticatedUser(request);
        teacher(user);
        boolean admin = user.getRole() == UserRole.ADMIN;
        Map<String, Object> result = row("SELECT x.*,a.archived_at FROM eqao_attempt x"
                        + " JOIN eqao_assignment a ON x.assignment_id=a.id JOIN students s ON s.id=x.student_id"
                        + " WHERE x.id=? AND (a.teacher_user_id=? OR (a.public_exam_code IS NOT NULL"
                        + (admin ? "" : " AND " + TEACHER_STUDENT) + "))",
                admin ? new Object[]{attempt, user.getId()} : new Object[]{attempt, user.getId(), user.getId()});
        result.put("viewer_id", user.getId());
        return result;
    }

    private Map<String, Object> teacherAssignment(long assignment, User user) {
        teacher(user);
        return row("SELECT * FROM eqao_assignment WHERE id=? AND (teacher_user_id=? OR public_exam_code IS NOT NULL)",
                assignment, user.getId());
    }

    private List<Map<String, Object>> teacherAttempts(long assignment, User user, Map<String, Object> settings) {
        boolean scoped = settings.get("public_exam_code") != null && user.getRole() != UserRole.ADMIN;
        return db.queryForList("SELECT x.* FROM eqao_attempt x JOIN students s ON s.id=x.student_id"
                        + " WHERE x.assignment_id=?" + (scoped ? " AND " + TEACHER_STUDENT : "") + " ORDER BY x.id DESC",
                scoped ? new Object[]{assignment, user.getId()} : new Object[]{assignment});
    }

    private Map<String, Object> itemRow(long attempt, String question) {
        return row("SELECT i.*,r.submitted_at,r.original_answer,r.is_correct FROM eqao_attempt_item i"
                + " LEFT JOIN eqao_response r ON i.attempt_id=r.attempt_id AND i.question_id=r.question_id"
                + " WHERE i.attempt_id=? AND i.question_id=?", attempt, question);
    }

    private void recordInteraction(long attempt, String question, Map<String, Object> item) {
        db.update("UPDATE eqao_attempt_item SET active_seconds=?, first_seen=COALESCE(first_seen,CURRENT_TIMESTAMP),"
                + "last_seen=CURRENT_TIMESTAMP WHERE attempt_id=? AND question_id=?", activeSeconds(item), attempt, question);
    }

    private static int activeSeconds(Map<String, Object> item) {
        Timestamp last = (Timestamp) item.get("last_seen");
        long gap = last == null ? 0L : (System.currentTimeMillis() - last.getTime()) / 1000L;
        int active = ((Number) item.get("active_seconds")).intValue();
        return active + (gap >= 0 && gap <= 20 ? (int) gap : 0);
    }

    private void audit(Object teacher, long assignment, Long attempt, String action) {
        db.update("INSERT INTO eqao_teacher_audit(teacher_user_id,assignment_id,attempt_id,action) VALUES(?,?,?,?)",
                teacher, assignment, attempt, action);
    }

    private static void requireOpenStage(Map<String, Object> state, Map<String, Object> item) {
        if (state.get("finished_at") != null || Boolean.TRUE.equals(state.get("session_b_pending"))
                || !Objects.equals(state.get("stage"), item.get("stage"))) {
            throw error(HttpStatus.CONFLICT, "This question is outside the open stage.");
        }
    }

    private static boolean practice(Map<String, Object> state) {
        return "PRACTICE".equals(state.get("mode"));
    }

    private static Timestamp timestamp(String value) {
        if (value.isEmpty()) return null;
        try {
            return Timestamp.from(Instant.parse(value));
        } catch (RuntimeException invalid) {
            throw error(HttpStatus.BAD_REQUEST, "Invalid date and time.");
        }
    }

    private static void checkAvailability(Map<String, Object> settings) {
        Timestamp now = Timestamp.from(Instant.now());
        Timestamp opens = (Timestamp) settings.get("opens_at");
        Timestamp closes = (Timestamp) settings.get("closes_at");
        if ((opens != null && now.before(opens)) || (closes != null && !now.before(closes))) {
            throw error(HttpStatus.CONFLICT, "The assessment is outside its availability window.");
        }
    }

    private long student(User user) {
        if (user.getRole() != UserRole.STUDENT) throw error(HttpStatus.FORBIDDEN, "Student role required.");
        return students.findByUser_Id(user.getId()).orElseThrow(() -> error(HttpStatus.FORBIDDEN, "Student profile required.")).getId();
    }

    private static void teacher(User user) {
        if (user.getRole() != UserRole.TEACHER && user.getRole() != UserRole.ADMIN) {
            throw error(HttpStatus.FORBIDDEN, "Teacher role required.");
        }
    }

    private Map<String, Object> row(String query, Object... args) {
        List<Map<String, Object>> found = db.queryForList(query, args);
        if (found.isEmpty()) throw error(HttpStatus.NOT_FOUND, "Record not found.");
        return found.get(0);
    }

    private JsonNode read(Object value) {
        if (value == null) return null;
        try {
            return json.readTree(value.toString());
        } catch (Exception invalid) {
            throw new IllegalStateException("Invalid stored EQAO answer", invalid);
        }
    }

    private long insert(String sql, Object... args) {
        GeneratedKeyHolder key = new GeneratedKeyHolder();
        db.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(sql, new String[]{"id"});
            for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
            return statement;
        }, key);
        return Objects.requireNonNull(key.getKey()).longValue();
    }

    private static ResponseStatusException error(HttpStatus status, String message) {
        return new ResponseStatusException(status, message);
    }
}
