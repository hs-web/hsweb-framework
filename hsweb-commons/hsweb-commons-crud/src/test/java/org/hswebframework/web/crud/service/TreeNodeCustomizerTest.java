package org.hswebframework.web.crud.service;

import org.hswebframework.web.crud.TestApplication;
import org.hswebframework.web.crud.entity.TestTreeSortEntity;
import org.hswebframework.web.id.IDGenerator;
import org.hswebframework.web.crud.events.EntityPrepareModifyEvent;
import org.hswebframework.web.crud.events.EntityBeforeModifyEvent;
import org.hswebframework.web.crud.events.EntityModifyEvent;
import org.springframework.context.event.EventListener;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.test.context.junit4.SpringRunner;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;

import static org.junit.Assert.*;

@RunWith(SpringRunner.class)
@SpringBootTest(classes = {TestApplication.class, TreeNodeCustomizerTest.CustomService.class,
    TreeNodeCustomizerTest.Events.class},
    properties = "spring.r2dbc.name=TreeNodeCustomizerTest")
public class TreeNodeCustomizerTest {

    @Autowired private CustomService service;

    @Autowired private Events events;

    @TestComponent
    public static class Events {
        final List<String> phases = new ArrayList<>();

        @EventListener
        public void prepare(EntityPrepareModifyEvent<TestTreeSortEntity> event) {
            if (event.getAfter().size() < 2) return;
            phases.add("prepare");
            assertFalse(event.getSubmittedValues().containsKey("group_id"));
            for (int i = 0; i < event.getAfter().size(); i++) {
                var row = event.getAfter().get(i);
                assertEquals(row.getGroupId(), event.getSubmittedValues(i).get("group_id"));
                if ("left".equals(row.getName())) row.setDefaultTest("prepared");
            }
        }

        @EventListener
        public void before(EntityBeforeModifyEvent<TestTreeSortEntity> event) {
            if (event.getAfter().size() < 2) return;
            phases.add("before");
            for (int i = 0; i < event.getAfter().size(); i++) {
                assertEquals("keep", event.getBefore().get(i).getDefaultTest());
                assertFalse(event.getSubmittedValues(i).containsKey("default_test"));
            }
        }

        @EventListener
        public void after(EntityModifyEvent<TestTreeSortEntity> event) {
            if (event.getAfter().size() < 2) return;
            phases.add("after");
            for (int i = 0; i < event.getAfter().size(); i++) {
                var row = event.getAfter().get(i);
                assertEquals(event.getBefore().get(i).getId(), row.getId());
                assertEquals(row.getGroupId(), event.getSubmittedValues(i).get("group_id"));
            }
        }
    }

    @Test
    public void batchMatchesOldRowsByIdAndKeepsPrepareChangesLocal() {
        var left = node("left");
        var right = node("right");
        service.save(List.of(left, right)).block();
        var patches = new LinkedHashMap<String, TestTreeSortEntity>();
        var one = new TestTreeSortEntity();
        one.setGroupId("one");
        var two = new TestTreeSortEntity();
        two.setGroupId("two");
        patches.put(right.getId(), two);
        patches.put("missing", one);
        patches.put(left.getId(), one);

        events.phases.clear();
        assertEquals(Integer.valueOf(2), service.getRepository().updateBatchById(patches).block());
        assertEquals(List.of("prepare", "before", "after"), events.phases);
        assertEquals("prepared", get(left).getDefaultTest());
        assertEquals("keep", get(right).getDefaultTest());
        assertEquals("one", get(left).getGroupId());
        assertEquals("two", get(right).getGroupId());
        assertNull(service.findById("missing").block());
    }

    @TestComponent
    public static class CustomService extends TestTreeSortEntityService {
        @Override
        public TreeNodeCustomizer<TestTreeSortEntity> treeNodeCustomizer() {
            return context -> {
                var node = context.node();
                var parent = context.parent();
                String group = parent == null ? node.getName() : parent.getGroupId() + "/" + node.getName();
                context.set(TestTreeSortEntity::setGroupId, group);
                return context.previous() == null || !Objects.equals(group, context.previous().getGroupId());
            };
        }
    }

    @Test
    public void derivesFromParentAcrossSavePatchAndMoveWithoutReplacingOtherColumns() {
        var first = node("first");
        var second = node("second");
        var child = node("child");
        var leaf = node("leaf");
        leaf.setParentId(child.getId());
        child.setParentId(first.getId());
        service.save(List.of(leaf, child, first, second)).block();
        assertEquals("first/child/leaf", get(leaf).getGroupId());

        assertNull(first.getGroupId());
        assertNull(first.getChildren());
        first.setName("renamed");
        service.save(first).block();
        assertEquals("renamed/child/leaf", get(leaf).getGroupId());
        var renamed = new TestTreeSortEntity();
        renamed.setName("branch");
        service.updateById(child.getId(), renamed).block();
        assertEquals("renamed/branch/leaf", get(leaf).getGroupId());

        var move = new TestTreeSortEntity();
        move.setParentId(second.getId());
        service.updateById(child.getId(), move).block();
        assertEquals("second/branch", get(child).getGroupId());
        var result = get(leaf);
        assertEquals("second/branch/leaf", result.getGroupId());
        assertTrue(result.getPath().startsWith(get(child).getPath() + "-"));
        assertEquals("keep", result.getDefaultTest());
    }

    private TestTreeSortEntity get(TestTreeSortEntity node) {
        return service.findById(node.getId()).block();
    }

    private static TestTreeSortEntity node(String name) {
        var node = new TestTreeSortEntity();
        node.setId(IDGenerator.MD5.generate());
        node.setName(name);
        node.setDefaultTest("keep");
        return node;
    }
}
