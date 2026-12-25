package com.github.klboke.kkrepo.server.staging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class StagingSelectorTest {

  @Test
  void readsSelectorFromQueryStringWithoutParsingOpaqueMultipartBodies() {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getContentType()).thenReturn("multipart/form-data");
    when(request.getQueryString()).thenReturn("repository=apt&stagingSession=raw%2Dsession");
    when(request.getHeader(StagingService.HEADER)).thenReturn(null);
    when(request.getAttribute(StagingCredentialService.SESSION_ATTRIBUTE)).thenReturn(null);

    assertEquals("raw-session", StagingSelector.resolve(request));
    verify(request, never()).getParameter(anyString());
  }

  @Test
  void ignoresOpaqueMultipartRequestsWithoutSelector() {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getContentType()).thenReturn("multipart/form-data");
    when(request.getQueryString()).thenReturn("repository=apt");

    assertEquals(null, StagingSelector.resolve(request));
    verify(request, never()).getParameter(anyString());
  }

  @Test
  void keepsReadingTheParameterForBoundaryMultipartAndRegularRequests() {
    HttpServletRequest multipart = mock(HttpServletRequest.class);
    when(multipart.getContentType())
        .thenReturn("multipart/form-data; boundary=kkrepo-boundary");
    when(multipart.getParameter(StagingSelector.QUERY_PARAMETER)).thenReturn("staged");
    assertEquals("staged", StagingSelector.resolve(multipart));

    HttpServletRequest form = mock(HttpServletRequest.class);
    when(form.getContentType()).thenReturn("application/x-www-form-urlencoded");
    when(form.getParameter(StagingSelector.QUERY_PARAMETER)).thenReturn("form-staged");
    assertEquals("form-staged", StagingSelector.resolve(form));
  }

  @Test
  void rejectsConflictingHeaderAndQuerySelectors() {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getContentType()).thenReturn("multipart/form-data");
    when(request.getQueryString()).thenReturn("stagingSession=query-session");
    when(request.getHeader(StagingService.HEADER)).thenReturn("header-session");

    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> StagingSelector.resolve(request));
    assertEquals(400, error.getStatusCode().value());
  }

  @Test
  void prefersTheHeaderWhenTheQueryStringIsAbsent() {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getContentType()).thenReturn("multipart/form-data");
    when(request.getHeader(StagingService.HEADER)).thenReturn("header-only");

    assertEquals("header-only", StagingSelector.resolve(request));
    verify(request, never()).getParameter(anyString());
  }
}
