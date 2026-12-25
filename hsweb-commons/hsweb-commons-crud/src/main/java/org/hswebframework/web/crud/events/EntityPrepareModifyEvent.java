package org.hswebframework.web.crud.events;

import lombok.Getter;
import org.hswebframework.web.event.DefaultAsyncEvent;

import java.io.Serializable;
import java.util.List;
import java.util.Map;
import java.util.Collections;
import java.util.LinkedHashMap;

/**
 * Awaited prepare phase of a partial update. Before/after retain mapped-column views;
 * submittedValues also exposes original virtual properties for validation and auditing.
 * @see org.hswebframework.web.crud.annotation.EnableEntityEvent
 * @param <E>
 */
@Getter
public class EntityPrepareModifyEvent<E> extends DefaultAsyncEvent implements Serializable{

    private static final long serialVersionUID = -7158901204884303777L;

    private final List<E> before;

    private final List<E> after;

    private final Class<E> entityType;

    private final Map<String, Object> submittedValues;

    @Getter(lombok.AccessLevel.NONE)
    private final List<Map<String, Object>> submittedRows;

    /** 按 before/after 的下标读取原始提交。普通更新的各行共用同一份提交值。 */
    public Map<String, Object> getSubmittedValues(int index) {
        return submittedRows == null ? submittedValues : submittedRows.get(index);
    }

    /** 批量更新只返回所有行相同的提交项，不把首行的值误用于其它行。 */
    public Map<String, Object> getSubmittedValues() {
        return submittedValues;
    }

    public EntityPrepareModifyEvent(List<E> before, List<E> after, Class<E> entityType) {
        this(before, after, entityType, Collections.emptyMap());
    }

    /** @since 5.0.3 */
    public EntityPrepareModifyEvent(List<E> before, List<E> after, Class<E> entityType, Map<String, Object> submittedValues) {
        this(before, after, entityType, submittedValues, null);
    }

    EntityPrepareModifyEvent(List<E> before, List<E> after, Class<E> entityType,
                             Map<String, Object> submittedValues, List<Map<String, Object>> submittedRows) {
        this.submittedRows = submittedRows;
        this.before = before;
        this.after = after;
        this.entityType = entityType;
        this.submittedValues = Collections.unmodifiableMap(new LinkedHashMap<>(submittedValues));
    }

    @Override
    public String toString() {
        return "EntityPrepareModifyEvent<" + entityType.getSimpleName() + ">\n{\nbefore:" + before + "\nafter: " + after + "\n}";
    }
}
