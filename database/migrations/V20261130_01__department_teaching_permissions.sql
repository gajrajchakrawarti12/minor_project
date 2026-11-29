-- Configure which departments may provide teachers to another department.
CREATE TABLE IF NOT EXISTS department_teaching_permissions (
    teaching_department_id BIGINT NOT NULL,
    teacher_department_id BIGINT NOT NULL,
    PRIMARY KEY (teaching_department_id, teacher_department_id),
    CONSTRAINT fk_teaching_permission_owner
        FOREIGN KEY (teaching_department_id) REFERENCES departments (id) ON DELETE CASCADE,
    CONSTRAINT fk_teaching_permission_provider
        FOREIGN KEY (teacher_department_id) REFERENCES departments (id) ON DELETE CASCADE,
    CONSTRAINT chk_no_self_teaching_permission
        CHECK (teaching_department_id <> teacher_department_id)
);
