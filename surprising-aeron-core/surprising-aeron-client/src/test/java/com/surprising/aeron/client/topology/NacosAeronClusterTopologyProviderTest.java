package com.surprising.aeron.client.topology;

import com.alibaba.nacos.api.naming.NamingService;
import com.alibaba.nacos.api.naming.pojo.Instance;
import com.surprising.product.api.ProductLine;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

class NacosAeronClusterTopologyProviderTest {

    @Test
    @DisplayName("Nacos 无实例时应直接失败，不回退静态地址")
    void shouldFailWhenNoInstances() throws Exception {
        NamingService namingService = Mockito.mock(NamingService.class);
        when(namingService.selectInstances(eq("surprising-aeron-core"), eq("DEFAULT_GROUP"), anyBoolean()))
                .thenReturn(List.of());

        try (NacosAeronClusterTopologyProvider provider = new NacosAeronClusterTopologyProvider(namingService)) {
            assertThatThrownBy(() -> provider.lookupHostnames(ProductLine.SPOT))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Failed to resolve Aeron cluster topology from Nacos")
                    .hasMessageContaining("Nacos returned no instances")
                    .hasMessageNotContaining("127.0.0.1");
        }
    }

    @Test
    @DisplayName("Nacos 存在 3 节点实例时应按 nodeId 升序解析主机列表")
    void shouldResolveThreeNodesOrderedByNodeId() throws Exception {
        NamingService namingService = Mockito.mock(NamingService.class);

        Instance node2 = instance("10.0.0.3", "2");
        Instance node0 = instance("10.0.0.1", "0");
        Instance node1 = instance("10.0.0.2", "1");

        when(namingService.selectInstances(eq("surprising-aeron-core"), eq("DEFAULT_GROUP"), anyBoolean()))
                .thenReturn(List.of(node2, node0, node1));

        try (NacosAeronClusterTopologyProvider provider = new NacosAeronClusterTopologyProvider(namingService)) {
            assertThat(provider.lookupHostnames(ProductLine.SPOT))
                    .containsExactly("10.0.0.1", "10.0.0.2", "10.0.0.3");
        }
    }

    @Test
    @DisplayName("查询异常后即使此前成功过，也不返回上次主机列表")
    void shouldNotReuseLastSuccessfulHostsWhenDiscoveryFails() throws Exception {
        NamingService namingService = Mockito.mock(NamingService.class);
        when(namingService.selectInstances(eq("surprising-aeron-core"), eq("DEFAULT_GROUP"), anyBoolean()))
                .thenReturn(List.of(instance("10.0.0.1", "0")))
                .thenThrow(new RuntimeException("nacos unavailable"));

        try (NacosAeronClusterTopologyProvider provider = new NacosAeronClusterTopologyProvider(namingService)) {
            assertThat(provider.lookupHostnames(ProductLine.SPOT)).containsExactly("10.0.0.1");
            assertThatThrownBy(() -> provider.lookupHostnames(ProductLine.SPOT))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Failed to resolve Aeron cluster topology from Nacos")
                    .hasMessageNotContaining("10.0.0.1");
        }
    }

    @Test
    @DisplayName("实例数不符合要求时应失败，不回退静态地址")
    void shouldFailWhenInstanceCountIsUnexpected() throws Exception {
        NamingService namingService = Mockito.mock(NamingService.class);
        when(namingService.selectInstances(eq("surprising-aeron-core"), eq("DEFAULT_GROUP"), anyBoolean()))
                .thenReturn(List.of(instance("10.0.0.1", "0"), instance("10.0.0.2", "1")));

        try (NacosAeronClusterTopologyProvider provider = new NacosAeronClusterTopologyProvider(namingService)) {
            assertThatThrownBy(() -> provider.lookupHostnames(ProductLine.SPOT))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("unexpected instance count (2)")
                    .hasMessageNotContaining("127.0.0.1");
        }
    }

    @Test
    @DisplayName("未提供 Nacos 地址时不能默认连 127.0.0.1:8848")
    void shouldRequireServerAddress() {
        assertThatThrownBy(() -> new NacosAeronClusterTopologyProvider(" "))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Nacos server address is required");
    }

    private static Instance instance(String ip, String nodeId) {
        Instance node = new Instance();
        node.setIp(ip);
        node.setMetadata(Map.of("productLine", "SPOT", "nodeId", nodeId));
        return node;
    }
}
