package com.backend.department;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.JoinTable;
import jakarta.persistence.ManyToMany;
import java.util.HashSet;
import java.util.Set;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "departments")
@AllArgsConstructor
@NoArgsConstructor
@Getter
@Setter
public class DepartmentEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 120)
    private String name;

    @Column(nullable = false, unique = true, length = 20)
    private String abbreviation;

    /** Departments whose teachers may teach subjects owned by this department. */
    @ManyToMany(fetch = FetchType.LAZY)
    @JoinTable(
            name = "department_teaching_permissions",
            joinColumns = @JoinColumn(name = "teaching_department_id"),
            inverseJoinColumns = @JoinColumn(name = "teacher_department_id"))
    private Set<DepartmentEntity> allowedTeacherDepartments = new HashSet<>();

    // Preserve the original three-argument constructor used by existing fixtures.
    public DepartmentEntity(Long id, String name, String abbreviation) {
        this.id = id;
        this.name = name;
        this.abbreviation = abbreviation;
    }
}
