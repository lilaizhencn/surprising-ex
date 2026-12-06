package com.surprising.aeron.cluster;

import io.aeron.cluster.service.Cluster;

/** 监听 Aeron Cluster 节点角色切换的监听器接口。 */
@FunctionalInterface
public interface ClusterRoleChangeListener {
    void onRoleChanged(Cluster.Role newRole);
}
