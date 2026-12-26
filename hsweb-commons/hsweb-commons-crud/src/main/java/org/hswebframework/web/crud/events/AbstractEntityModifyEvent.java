package org.hswebframework.web.crud.events;

import org.hswebframework.web.event.DefaultAsyncEvent;

import java.io.Serializable;
import java.util.List;
import java.util.Map;

/** 修改准备、校验和完成阶段共用的逐行提交视图。原有序列化字段仍由具体事件持有。 */
public abstract class AbstractEntityModifyEvent<E> extends DefaultAsyncEvent implements Serializable {

    private static final long serialVersionUID = 1L;

    private final List<Map<String, Object>> submittedRows;

    AbstractEntityModifyEvent(List<Map<String, Object>> submittedRows) {
        this.submittedRows = submittedRows;
    }

    public abstract Class<E> getEntityType();

    public abstract List<E> getBefore();

    public abstract List<E> getAfter();

    /** 普通更新的原始提交值，批量更新时只包含各行相同的提交项。 */
    public abstract Map<String, Object> getSubmittedValues();

    /** 按 before/after 下标读取对应行的原始提交，不受 Prepare 回填影响。 */
    public Map<String, Object> getSubmittedValues(int index) {
        return submittedRows == null ? getSubmittedValues() : submittedRows.get(index);
    }
}
