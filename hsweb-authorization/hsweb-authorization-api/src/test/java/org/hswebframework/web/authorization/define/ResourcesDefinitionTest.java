package org.hswebframework.web.authorization.define;

import org.hswebframework.web.authorization.annotation.Logical;
import org.hswebframework.web.authorization.simple.SimpleAuthentication;
import org.hswebframework.web.authorization.simple.SimplePermission;
import org.junit.Test;

import java.util.Collection;
import java.util.Set;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ResourcesDefinitionTest {

    @Test
    public void onlyExplicitOrAcceptsEitherAction() {
        SimpleAuthentication reader = granted("document", "read");
        assertFalse(reader.hasPermission("document", "read", "write"));
        for (Logical logical : new Logical[]{Logical.DEFAULT, Logical.AND}) {
            ResourcesDefinition resources = documents(logical);
            assertFalse(resources.hasPermission(reader));
            assertTrue(resources.hasPermission(granted("document", "read", "write")));
        }

        ResourcesDefinition resources = documents(Logical.OR);
        assertTrue(resources.hasPermission(reader));
        assertTrue(resources.hasPermission(granted("document", "write")));
        assertFalse(resources.hasPermission(granted("document", "delete")));
        assertFalse(resources.hasPermission(granted("other", "read")));
        assertTrue(resources.hasPermission(granted("document", "*")));
        assertTrue(resources.hasPermission(granted("*", "write")));
    }

    @Test
    public void combinesResourcesIndependentlyOfTheirActions() {
        ResourcesDefinition resources = documents(Logical.OR);
        resources.addResource(ResourceDefinition.of("folder", "Folder").addAction("list", "List"), false);
        SimpleAuthentication reader = granted("document", "read");
        assertTrue(resources.hasPermission(reader));
        resources.setLogical(Logical.OR);
        assertTrue(resources.hasPermission(reader));
        assertFalse(resources.hasPermission(granted("document", "delete")));

        resources.setLogical(Logical.AND);
        assertFalse(resources.hasPermission(reader));
        reader.addPermission(SimplePermission.builder().id("folder").actions(Set.of("list")).build());
        assertTrue(resources.hasPermission(reader));
    }

    @Test
    public void checksResourcePresenceAndUsesMergedActions() {
        ResourcesDefinition resources = new ResourcesDefinition();
        ResourceDefinition document = ResourceDefinition.of("document", "Document");
        document.setLogical(Logical.OR);
        resources.addResource(document, false);
        SimpleAuthentication writer = granted("document", "write");
        assertFalse(resources.hasPermission(new SimpleAuthentication()));
        assertTrue(resources.hasPermission(writer));

        resources.addResource(ResourceDefinition.of("document", "Document").addAction("read", "Read"), true);
        assertFalse(resources.hasPermission(writer));
        resources.addResource(ResourceDefinition.of("document", "Document").addAction("write", "Write"), true);
        assertTrue(resources.hasPermission(writer));
        assertTrue(resources.hasPermission(granted("document", "read")));
    }

    @Test
    public void delegatesToCustomAuthenticationForEachAlternative() {
        SimpleAuthentication authentication = new SimpleAuthentication() {
            @Override
            public boolean hasPermission(String permissionId, Collection<String> actions) {
                return "document".equals(permissionId) && actions.size() == 1 && actions.contains("write");
            }
        };
        assertTrue(documents(Logical.OR).hasPermission(authentication));
        assertFalse(documents(Logical.AND).hasPermission(authentication));
    }

    private static ResourcesDefinition documents(Logical logical) {
        ResourceDefinition document = ResourceDefinition.of("document", "Document")
                                                         .addAction("read", "Read")
                                                         .addAction("write", "Write");
        document.setLogical(logical);
        ResourcesDefinition resources = new ResourcesDefinition();
        resources.addResource(document, false);
        return resources;
    }

    private static SimpleAuthentication granted(String resource, String... actions) {
        SimpleAuthentication authentication = new SimpleAuthentication();
        authentication.addPermission(SimplePermission.builder().id(resource).actions(Set.of(actions)).build());
        return authentication;
    }
}
