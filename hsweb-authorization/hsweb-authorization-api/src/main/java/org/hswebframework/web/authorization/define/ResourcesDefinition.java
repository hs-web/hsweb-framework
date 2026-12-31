package org.hswebframework.web.authorization.define;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Getter;
import lombok.Setter;
import org.apache.commons.collections4.CollectionUtils;
import org.hswebframework.web.authorization.Authentication;
import org.hswebframework.web.authorization.Permission;
import org.hswebframework.web.authorization.annotation.Logical;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Getter
@Setter
public class ResourcesDefinition {

    private final Set<ResourceDefinition> resources = ConcurrentHashMap.newKeySet();

    private Logical logical = Logical.DEFAULT;

    private Phased phased = Phased.before;

    public void clear() {
        resources.clear();
    }

    public void addResource(ResourceDefinition resource, boolean merge) {
        ResourceDefinition definition = getResource(resource.getId()).orElse(null);
        if (definition != null) {
            if (merge) {
                resource.getActions()
                        .stream()
                        .map(ResourceActionDefinition::copy)
                        .forEach(definition::addAction);
            } else {
                resources.remove(definition);
            }
        }
        resources.add(resource.copy());

    }


    public Optional<ResourceDefinition> getResource(String id) {
        return resources
            .stream()
            .filter(resource -> resource.getId().equals(id))
            .findAny();
    }

    @JsonIgnore
    public List<ResourceDefinition> getDataAccessResources() {
        return resources
            .stream()
            .filter(ResourceDefinition::hasDataAccessAction)
            .collect(Collectors.toList());
    }

    public boolean hasPermission(Permission permission) {
        if (CollectionUtils.isEmpty(resources)) {
            return true;
        }
        return getResource(permission.getId())
            .filter(resource -> resource.hasAction(permission.getActions()))
            .isPresent();
    }

    public boolean isEmpty() {
        return resources.isEmpty();
    }

    public boolean hasPermission(Authentication authentication) {

        int size = resources.size();
        if (size == 0) {
            return true;
        }
        if (size == 1) {
            for (ResourceDefinition resource : resources) {
                if (hasPermission(authentication, resource)) {
                    return true;
                }
            }
            return false;
        }

        if (logical == Logical.AND) {
            return resources
                .stream()
                .allMatch(resource -> hasPermission(authentication, resource));
        }

        return resources
            .stream()
            .anyMatch(resource -> hasPermission(authentication, resource));
    }

    private static boolean hasPermission(Authentication authentication, ResourceDefinition resource) {
        Set<String> actions = resource.getActionIds();
        if (resource.getLogical() == Logical.OR && actions.size() > 1) {
            return actions
                .stream()
                .anyMatch(action -> authentication.hasPermission(resource.getId(), Collections.singleton(action)));
        }
        return authentication.hasPermission(resource.getId(), actions);
    }
}
