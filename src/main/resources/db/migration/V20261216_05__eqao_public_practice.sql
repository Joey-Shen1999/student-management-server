ALTER TABLE eqao_assignment ALTER COLUMN teacher_user_id DROP NOT NULL;
ALTER TABLE eqao_assignment ADD COLUMN public_exam_code VARCHAR(32) UNIQUE;
ALTER TABLE eqao_assignment ADD CONSTRAINT eqao_assignment_owner_kind
    CHECK ((teacher_user_id IS NOT NULL AND public_exam_code IS NULL)
           OR (teacher_user_id IS NULL AND public_exam_code IS NOT NULL));

INSERT INTO eqao_assignment (public_exam_code, title, mode, minutes, max_attempts, accommodations)
VALUES ('mth1w-mock01-v1', 'Grade 9 Mathematics — EQAO-Style Mock Exam 01', 'PRACTICE', 60, 1, '');
