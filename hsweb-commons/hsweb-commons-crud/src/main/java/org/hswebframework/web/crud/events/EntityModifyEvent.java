package org.hswebframework.web.crud.events;

import lombok.Getter;

import java.util.List;
import java.util.Map;
import java.util.Collections;
import java.util.LinkedHashMap;

/**
 * Awaited after phase of a partial update. Before/after retain mapped-column views rather than
 * reloading external virtual storage; submittedValues preserves the original patch for auditing.
 * @see org.hswebframework.web.crud.annotation.EnableEntityEvent
 * @param <E>
 */
@Getter
public class EntityModifyEvent<E> extends AbstractEntityModifyEvent<E> {

    private static final long serialVersionUID = -7158901204884303777L;

    private final List<E> before;

    private final List<E> after;

    private final Class<E> entityType;

    private final Map<String, Object> submittedValues;

    public EntityModifyEvent(List<E> before, List<E> after, Class<E> entityType) {
        this(before, after, entityType, Collections.emptyMap());
    }

    /** @since 5.0.3 */
    public EntityModifyEvent(List<E> before, List<E> after, Class<E> entityType, Map<String, Object> submittedValues) {
        this(before, after, entityType, submittedValues, null);
    }

    EntityModifyEvent(List<E> before, List<E> after, Class<E> entityType,
                      Map<String, Object> submittedValues, List<Map<String, Object>> submittedRows) {
        super(submittedRows);
        this.before = before;
        this.after = after;
        this.entityType = entityType;
        this.submittedValues = Collections.unmodifiableMap(new LinkedHashMap<>(submittedValues));
    }

    @Override
    public String toString() {
        return "EntityModifyEvent<" + entityType.getSimpleName() + ">\n{\nbefore:" + before + "\nafter: " + after + "\n}";
    }
}
