/*
 * Copyright 2026 EPAM Systems
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.epam.reportportal.auth.integration.saml;

import static com.epam.reportportal.auth.integration.saml.SamlTestFixtures.ACS_LOCATION;
import static com.epam.reportportal.auth.integration.saml.SamlTestFixtures.registration;
import static com.epam.reportportal.auth.integration.saml.SamlTestFixtures.response;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.epam.reportportal.auth.entity.user.User;
import com.epam.reportportal.auth.entity.user.UserRole;
import com.epam.reportportal.auth.integration.saml.SamlTestFixtures.Identity;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.saml2.provider.service.authentication.Saml2AuthenticationToken;
import org.springframework.security.saml2.provider.service.registration.RelyingPartyRegistration;

class ReportPortalSamlAuthenticationManagerTest {

  private static final Identity IDP = Identity.generate("idp");
  private static final Identity OTHER = Identity.generate("other");
  private static final String ADMIN_EMAIL = "admin@reportportal.internal";

  private final RelyingPartyRegistration registration = registration(ACS_LOCATION,
      IDP.certificate());

  private SamlUserReplicator replicator;
  private ReportPortalSamlAuthenticationManager manager;

  @BeforeEach
  void setUp() {
    replicator = mock(SamlUserReplicator.class);
    User user = new User();
    user.setLogin("someone");
    user.setRole(UserRole.USER);
    when(replicator.replicateUser(any())).thenReturn(user);
    manager = new ReportPortalSamlAuthenticationManager(replicator);
  }

  @AfterEach
  void tearDown() {
    SecurityContextHolder.clearContext();
  }

  private Authentication authenticate(RelyingPartyRegistration registration, String xml) {
    return manager.authenticate(new Saml2AuthenticationToken(registration, xml));
  }

  private void assertRejected(RelyingPartyRegistration registration, String xml) {
    assertThrows(AuthenticationException.class, () -> authenticate(registration, xml));
    verify(replicator, never()).replicateUser(any());
  }

  @Test
  void unsignedResponseIsRejected() {
    String xml = response().nameId(ADMIN_EMAIL).build();
    assertRejected(registration, xml);
  }

  @Test
  void unsignedResponseWithAdminRoleIsRejected() {
    String xml = response().nameId("new@attacker.test").attribute("roles", "admin").build();
    assertRejected(registration, xml);
  }

  @Test
  void responseSignedWithUnknownKeyIsRejected() {
    String xml = response().nameId(ADMIN_EMAIL).signedBy(OTHER).build();
    assertRejected(registration, xml);
  }

  @Test
  void registrationWithoutVerificationCertificateRejectsSignedResponse() {
    String xml = response().signedBy(IDP).build();
    assertRejected(registration(ACS_LOCATION), xml);
  }

  @Test
  void responseModifiedAfterSigningIsRejected() {
    String xml = response().nameId("someone@example.com").signedBy(IDP).build()
        .replace("someone@example.com", ADMIN_EMAIL);
    assertRejected(registration, xml);
  }

  @Test
  void unsignedAssertionAddedToSignedAssertionIsRejected() {
    String xml = response().signedBy(IDP).signAssertionOnly().injectUnsignedAssertion(ADMIN_EMAIL)
        .build();
    assertRejected(registration, xml);
  }

  @Test
  void responseFromOtherIssuerIsRejected() {
    String xml = response().issuer("https://evil-idp.attacker.test/metadata").signedBy(IDP).build();
    assertRejected(registration, xml);
  }

  @Test
  void expiredAssertionIsRejected() {
    String xml = response().notOnOrAfter(Instant.now().minus(Duration.ofHours(1))).signedBy(IDP)
        .build();
    assertRejected(registration, xml);
  }

  /**
   * A comment does not change the signature (exclusive canonicalization without comments), but
   * could change the NameID that resolves the user.
   */
  @Test
  void commentInsideSignedNameIdIsRejected() {
    String signedNameId = ADMIN_EMAIL + ".attacker.test";
    String xml = response().nameId(signedNameId).signedBy(IDP).build()
        .replace(">" + signedNameId + "<", ">" + ADMIN_EMAIL + "<!---->.attacker.test<");
    assertRejected(registration, xml);
  }

  @Test
  void signedResponseIsAccepted() {
    String xml = response().signedBy(IDP).build();

    Authentication authentication = authenticate(registration, xml);

    assertEquals("someone", authentication.getName());
    verify(replicator).replicateUser(any());
  }

  @Test
  void responseWithSignedAssertionIsAccepted() {
    String xml = response().signedBy(IDP).signAssertionOnly().build();

    assertEquals("someone", authenticate(registration, xml).getName());
  }

  @Test
  void otherAudienceIsAccepted() {
    String xml = response().audience("reportportal").signedBy(IDP).build();

    assertEquals("someone", authenticate(registration, xml).getName());
  }

  @Test
  void otherDestinationAndRecipientAreAccepted() {
    String xml = response().destination("https://rp.example.com/uat/login/saml2/sso/test-idp")
        .signedBy(IDP).build();

    assertEquals("someone", authenticate(registration, xml).getName());
  }

  @Test
  void inResponseToWithoutStoredRequestIsAccepted() {
    String xml = response().inResponseTo("_request-1").signedBy(IDP).build();

    assertEquals("someone", authenticate(registration, xml).getName());
  }
}
