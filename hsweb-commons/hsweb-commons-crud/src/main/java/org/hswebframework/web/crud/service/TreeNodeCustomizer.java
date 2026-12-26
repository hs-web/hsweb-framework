package org.hswebframework.web.crud.service;

import java.util.function.BiConsumer;

/**
 * 在树关系确定后，按父子顺序计算业务字段。实现只通过 {@link Context#set} 写入，
 * 返回 true 表示结果发生变化，需要继续计算未显式提交的直接下级。
 * 显式提交的节点始终参与计算。回调不得执行数据库操作。
 */
@FunctionalInterface
public interface TreeNodeCustomizer<E> {

    boolean customize(Context<E> context);

    /**
     * 单节点按 ID 局部更新，且树结构未变化时，是否仍需准备树并执行回调。
     * 默认保持完整流程。仅在提交不影响任何派生字段时才可返回 false。
     */
    default boolean requiresTree(E input, E previous) {
        return true;
    }

    /**
     * @param node 当前节点，按 ID 更新时已合并非空输入
     * @param previous 持久化旧值，新节点为 null
     * @param parent 已处理的当前上级，根节点为 null
     * @param previousParent 变更前的上级，根节点或新增时为 null
     * @param input 显式输入，联动下级为 null
     * @param changes 本次写入对象，局部更新和联动下级仅包含要写入的列
     */
    record Context<E>(E node, E previous, E parent, E previousParent, E input, E changes) {

        /** 同时更新子节点看到的父级快照和本次持久化的字段。 */
        public <V> void set(BiConsumer<E, V> setter, V value) {
            setter.accept(node, value);
            if (changes != node) {
                setter.accept(changes, value);
            }
        }
    }
}
