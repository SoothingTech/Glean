package com.soothingtech.glean.task.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;

/**
 * 本地地点词典条目，对应表 {@code poi}（V7）。
 *
 * <p>只存"用户自己的取件点/楼宇"这类少量地名，不做全量地址库，
 * 也不调用任何外部地图服务（#32 硬约束）。
 */
@Entity
@Table(name = "poi")
public class Poi {

    /** 词条参与匹配所需的最小码位数：单字词不做匹配（V8 同步把 name 约束收到 >=2） */
    public static final int MIN_TERM_CODEPOINTS = 2;

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "name", nullable = false, length = 64)
    private String name;

    /** 别名数组，可直接写 JSON 数组字面量（jsonb 列） */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "aliases", nullable = false)
    private List<String> aliases = new ArrayList<>();

    @Column(name = "area", length = 32)
    private String area;

    @Column(name = "enabled", nullable = false)
    private boolean enabled;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;

    protected Poi() {
    }

    public Poi(UUID userId, String name, List<String> aliases, String area, boolean enabled) {
        this.id = UUID.randomUUID();
        this.userId = userId;
        this.name = name;
        this.aliases = aliases == null ? new ArrayList<>() : new ArrayList<>(new LinkedHashSet<>(aliases));
        this.area = area;
        this.enabled = enabled;
        this.createdAt = OffsetDateTime.now();
        this.updatedAt = this.createdAt;
    }

    /**
     * 参与匹配的全部写法：正式名 + 别名，按<b>码位长度</b>降序，且过滤掉码位不足 2 的词。
     *
     * <p>过滤短词是 #32 返修 B1 的核心：单字词条（如「门」「楼」）在中文里会出现于
     * 「南门」「教学楼」等任意词内部，做纯子串匹配必然误命中。
     * 排序用码位而非 {@code String.length()}，避免 emoji / 代理对导致长度判断错位。
     */
    public List<String> matchTerms() {
        LinkedHashSet<String> all = new LinkedHashSet<>();
        if (name != null && !name.isBlank()) {
            all.add(name.strip());
        }
        if (aliases != null) {
            for (String alias : aliases) {
                if (alias != null && !alias.isBlank()) {
                    all.add(alias.strip());
                }
            }
        }
        return all.stream()
                .filter(term -> term != null && !term.isBlank())
                .filter(term -> codepointLength(term) >= MIN_TERM_CODEPOINTS)
                .sorted((a, b) -> Integer.compare(codepointLength(b), codepointLength(a)))
                .toList();
    }

    private static int codepointLength(String value) {
        return value.codePointCount(0, value.length());
    }

    public UUID getId() {
        return id;
    }

    public UUID getUserId() {
        return userId;
    }

    public String getName() {
        return name;
    }

    public List<String> getAliases() {
        return aliases;
    }

    public String getArea() {
        return area;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }
}
