package com.github.klboke.kkrepo.server.catalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

class GroupWriteTargetServiceTest {
  private final RepositoryDao repositories = mock(RepositoryDao.class);

  @Test
  void usesTheConfiguredHostedMember() {
    RepositoryRecord group = repository(10, "group", RepositoryType.GROUP, null);
    RepositoryRecord hosted = repository(11, "hosted", RepositoryType.HOSTED, null);
    when(repositories.findById(10)).thenReturn(java.util.Optional.of(group));
    when(repositories.listMembers(10)).thenReturn(List.of(hosted));
    GroupWriteTargetService service = new GroupWriteTargetService(repositories);

    assertEquals("hosted", service.writeTargetRecord(group).orElseThrow().name());
  }

  @Test
  void fallsBackToTheFirstHostedMemberInOrder() {
    RepositoryRecord group = repository(10, "group", RepositoryType.GROUP, null);
    RepositoryRecord proxy = repository(11, "proxy", RepositoryType.PROXY, null);
    RepositoryRecord hosted = repository(12, "hosted", RepositoryType.HOSTED, null);
    when(repositories.findById(10)).thenReturn(java.util.Optional.of(group));
    when(repositories.listMembers(10)).thenReturn(List.of(proxy, hosted));
    GroupWriteTargetService service = new GroupWriteTargetService(repositories);

    assertEquals(12, service.writeTargetRecord(group).orElseThrow().id());
  }

  @Test
  void resolvesNestedGroupsAndRejectsMissingTargets() {
    RepositoryRecord group = repository(10, "group", RepositoryType.GROUP, null);
    RepositoryRecord nested = repository(11, "nested", RepositoryType.GROUP, null);
    RepositoryRecord hosted = repository(12, "hosted", RepositoryType.HOSTED, null);
    when(repositories.findById(10)).thenReturn(java.util.Optional.of(group));
    when(repositories.listMembers(10)).thenReturn(List.of(nested));
    when(repositories.listMembers(11)).thenReturn(List.of(hosted));
    GroupWriteTargetService service = new GroupWriteTargetService(repositories);

    assertEquals(12, service.writeTargetRecord(group).orElseThrow().id());
    assertTrue(service.writeTargetRecord(repository(20, "empty", RepositoryType.GROUP, null))
        .isEmpty());
  }

  @Test
  void readsTheConfiguredWriteRepositoryAttribute() {
    RepositoryRecord group = repository(
        10, "group", RepositoryType.GROUP, "hosted");
    RepositoryRecord hosted = repository(11, "hosted", RepositoryType.HOSTED, null);
    when(repositories.findById(10)).thenReturn(java.util.Optional.of(group));
    when(repositories.listMembers(10)).thenReturn(List.of(hosted));
    GroupWriteTargetService service = new GroupWriteTargetService(repositories);

    assertEquals(11, service.writeTargetRecord(group).orElseThrow().id());
  }

  @Test
  void redirectsOnlyGroupWritesAndLeavesSelfRoutedFormatsAlone() {
    RepositoryRuntime hosted = runtime(
        11, "hosted", RepositoryFormat.RAW, RepositoryType.HOSTED, List.of());
    RepositoryRuntime group = runtime(
        10, "group", RepositoryFormat.RAW, RepositoryType.GROUP, List.of(hosted));
    RepositoryRuntime lfsGroup = runtime(12, "lfs", RepositoryFormat.GITLFS, RepositoryType.GROUP,
        List.of(runtime(13, "lfs-hosted", RepositoryFormat.GITLFS, RepositoryType.HOSTED, List.of())));
    RepositoryRuntime proxiesOnly = runtime(14, "proxies", RepositoryFormat.RAW, RepositoryType.GROUP,
        List.of(runtime(15, "proxy", RepositoryFormat.RAW, RepositoryType.PROXY, List.of())));
    GroupWriteTargetService service = new GroupWriteTargetService(repositories);

    for (HttpMethod write : List.of(HttpMethod.PUT, HttpMethod.POST, HttpMethod.DELETE)) {
      assertEquals(hosted, service.prepareRuntime(group, write, "a", null));
      assertEquals(lfsGroup, service.prepareRuntime(lfsGroup, write, "a", null));
      assertEquals(proxiesOnly, service.prepareRuntime(proxiesOnly, write, "a", null));
    }
    assertEquals(group, service.prepareRuntime(group, HttpMethod.GET, "a", null));
    assertEquals(hosted, service.prepareRuntime(hosted, HttpMethod.PUT, "a", null));
  }

  private static RepositoryRuntime runtime(
      long id, String name, RepositoryFormat format, RepositoryType type,
      List<RepositoryRuntime> members) {
    return new RepositoryRuntime(id, name, format, type, format.id() + "-" + name, true, 1L,
        "ALLOW", null, null, false, null, null, null, null, null, members);
  }

  private static RepositoryRecord repository(
      long id, String name, RepositoryType type, String writeRepository) {
    Map<String, Object> group = writeRepository == null
        ? Map.of() : Map.of("writeRepository", writeRepository);
    return new RepositoryRecord(
        id, name, RepositoryFormat.RAW, type, "raw-" + type.name().toLowerCase(), true, 1L,
        null, null, null, null, type == RepositoryType.HOSTED ? "ALLOW" : null, true,
        type == RepositoryType.GROUP ? Map.of("group", group) : Map.of());
  }
}
