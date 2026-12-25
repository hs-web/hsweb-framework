package org.hswebframework.web.crud.service;

import org.hswebframework.web.crud.TestApplication;
import org.hswebframework.web.crud.entity.TestTreeSortEntity;
import org.hswebframework.web.id.IDGenerator;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.test.context.junit4.SpringRunner;

import java.util.List;
import java.util.Objects;

import static org.junit.Assert.*;

@RunWith(SpringRunner.class)
@SpringBootTest(classes = {TestApplication.class, TreeNodeCustomizerTest.CustomService.class},
    properties = "spring.r2dbc.name=TreeNodeCustomizerTest")
public class TreeNodeCustomizerTest {

    @Autowired private CustomService service;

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
