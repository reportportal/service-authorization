/*
 * Copyright 2019 EPAM Systems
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

import com.epam.reportportal.auth.entity.user.User;
import com.epam.reportportal.auth.util.AuthUtils;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.xml.namespace.QName;
import lombok.extern.slf4j.Slf4j;
import org.opensaml.saml.common.assertion.AssertionValidationException;
import org.opensaml.saml.common.assertion.ValidationContext;
import org.opensaml.saml.common.assertion.ValidationResult;
import org.opensaml.saml.saml2.assertion.ConditionValidator;
import org.opensaml.saml.saml2.assertion.SAML20AssertionValidator;
import org.opensaml.saml.saml2.assertion.SAML2AssertionValidationParameters;
import org.opensaml.saml.saml2.assertion.impl.AudienceRestrictionConditionValidator;
import org.opensaml.saml.saml2.assertion.impl.BearerSubjectConfirmationValidator;
import org.opensaml.saml.saml2.assertion.impl.DelegationRestrictionConditionValidator;
import org.opensaml.saml.saml2.assertion.impl.ProxyRestrictionConditionValidator;
import org.opensaml.saml.saml2.core.Assertion;
import org.opensaml.saml.saml2.core.Audience;
import org.opensaml.saml.saml2.core.AudienceRestriction;
import org.opensaml.saml.saml2.core.Condition;
import org.opensaml.saml.saml2.core.OneTimeUse;
import org.opensaml.saml.saml2.core.SubjectConfirmation;
import org.opensaml.saml.saml2.core.SubjectConfirmationData;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.saml2.core.Saml2Error;
import org.springframework.security.saml2.core.Saml2ErrorCodes;
import org.springframework.security.saml2.core.Saml2ResponseValidatorResult;
import org.springframework.security.saml2.provider.service.authentication.DefaultSaml2AuthenticatedPrincipal;
import org.springframework.security.saml2.provider.service.authentication.OpenSaml4AuthenticationProvider;
import org.springframework.security.saml2.provider.service.authentication.OpenSaml4AuthenticationProvider.AssertionToken;
import org.springframework.security.saml2.provider.service.authentication.OpenSaml4AuthenticationProvider.ResponseToken;
import org.springframework.security.saml2.provider.service.authentication.Saml2Authentication;
import org.springframework.security.saml2.provider.service.authentication.Saml2AuthenticationException;
import org.springframework.security.saml2.provider.service.authentication.Saml2AuthenticationToken;
import org.springframework.security.saml2.provider.service.registration.RelyingPartyRegistration;
import org.springframework.stereotype.Component;

/**
 * Implementation of authentication manager for SAML integration.
 *
 * <p>A SAML response is validated by Spring Security's {@link OpenSaml4AuthenticationProvider}
 * before a user is resolved: the response or every assertion must be signed with a certificate
 * from the identity provider metadata, the issuer must be the identity provider entity ID, the
 * status must be success and the assertion must be within its validity period. The audience, the
 * destination, the recipient and InResponseTo are not enforced, because existing installations
 * were never required to configure them consistently; audience and destination mismatches are
 * logged.
 *
 * @author Yevgeniy Svalukhin
 */
@Slf4j
@Component
public class ReportPortalSamlAuthenticationManager implements AuthenticationManager {

  private static final Duration CLOCK_SKEW = Duration.ofMinutes(5);

  /**
   * Response checks that are logged instead of enforced.
   */
  private static final Set<String> NOT_ENFORCED_RESPONSE_ERRORS = Set.of(
      Saml2ErrorCodes.INVALID_DESTINATION, Saml2ErrorCodes.INVALID_IN_RESPONSE_TO);

  /**
   * Validator of the assertion conditions, subject confirmation and issuer, built as Spring
   * Security's default one. Spring Security's default validator requires OpenSAML 4.1 or later.
   * Signatures are verified by {@link OpenSaml4AuthenticationProvider} before.
   */
  private static final SAML20AssertionValidator ASSERTION_VALIDATOR = new SAML20AssertionValidator(
      List.of(new AudienceRestrictionConditionValidator(),
          new DelegationRestrictionConditionValidator(), new ProxyRestrictionConditionValidator(),
          new ConditionValidator() {
            @Override
            public QName getServicedCondition() {
              return OneTimeUse.DEFAULT_ELEMENT_NAME;
            }

            @Override
            public ValidationResult validate(Condition condition, Assertion assertion,
                ValidationContext context) {
              return ValidationResult.VALID;
            }
          }),
      List.of(new BearerSubjectConfirmationValidator() {
        @Override
        protected ValidationResult validateAddress(SubjectConfirmation confirmation,
            Assertion assertion, ValidationContext context, boolean required) {
          return ValidationResult.VALID;
        }
      }),
      List.of(), null, null) {
    @Override
    protected ValidationResult validateSignature(Assertion assertion, ValidationContext context) {
      return ValidationResult.VALID;
    }
  };

  private final SamlUserReplicator samlUserReplicator;

  private final OpenSaml4AuthenticationProvider samlResponseValidator;

  public ReportPortalSamlAuthenticationManager(SamlUserReplicator samlUserReplicator) {
    this.samlUserReplicator = samlUserReplicator;
    this.samlResponseValidator = new OpenSaml4AuthenticationProvider();
    this.samlResponseValidator.setResponseValidator(
        ReportPortalSamlAuthenticationManager::validateResponse);
    this.samlResponseValidator.setAssertionValidator(
        ReportPortalSamlAuthenticationManager::validateAssertion);
  }

  @Override
  public Authentication authenticate(Authentication authentication) throws AuthenticationException {
    if (authentication instanceof Saml2AuthenticationToken defaultSamlAuthentication) {

      // Throws Saml2AuthenticationException if the response is not valid
      Authentication validated = samlResponseValidator.authenticate(defaultSamlAuthentication);
      checkSameNameId(defaultSamlAuthentication, validated);

      User user = samlUserReplicator.replicateUser(defaultSamlAuthentication);

      Saml2Authentication saml2Authentication = new Saml2Authentication(
          new DefaultSaml2AuthenticatedPrincipal(user.getLogin(),
              Collections.emptyMap()),
          defaultSamlAuthentication.getSaml2Response(), AuthUtils.AS_AUTHORITIES.apply(user.getRole()));

      SecurityContextHolder.getContext().setAuthentication(saml2Authentication);

      return saml2Authentication;
    }
    throw new BadCredentialsException("Bad credentials");
  }

  /**
   * The user is resolved from the NameID that {@link SamlResponseParser} reads. It must be the one
   * of the validated assertion.
   */
  private static void checkSameNameId(Saml2AuthenticationToken token, Authentication validated) {
    String parsedNameId;
    try {
      parsedNameId = SamlResponseParser.parseSamlResponse(token.getSaml2Response()).getNameId()
          .value();
    } catch (Exception e) {
      throw new Saml2AuthenticationException(
          new Saml2Error(Saml2ErrorCodes.MALFORMED_RESPONSE_DATA, "Unable to read SAML response"),
          e);
    }
    if (!Objects.equals(parsedNameId, validated.getName())) {
      throw new Saml2AuthenticationException(new Saml2Error(Saml2ErrorCodes.INVALID_ASSERTION,
          "NameID of the SAML response does not match the validated assertion"));
    }
  }

  private static Saml2ResponseValidatorResult validateResponse(ResponseToken responseToken) {
    Saml2ResponseValidatorResult result =
        OpenSaml4AuthenticationProvider.createDefaultResponseValidator().convert(responseToken);
    if (result == null || !result.hasErrors()) {
      return Saml2ResponseValidatorResult.success();
    }
    List<Saml2Error> enforced = result.getErrors().stream()
        .filter(error -> {
          if (NOT_ENFORCED_RESPONSE_ERRORS.contains(error.getErrorCode())) {
            log.warn("SAML response check not enforced: {}", error.getDescription());
            return false;
          }
          return true;
        })
        .toList();
    return enforced.isEmpty()
        ? Saml2ResponseValidatorResult.success()
        : Saml2ResponseValidatorResult.failure(enforced);
  }

  private static Saml2ResponseValidatorResult validateAssertion(AssertionToken assertionToken) {
    Assertion assertion = assertionToken.getAssertion();
    ValidationContext context = assertionValidationContext(assertionToken);
    String failure;
    try {
      if (ASSERTION_VALIDATOR.validate(assertion, context) == ValidationResult.VALID) {
        return Saml2ResponseValidatorResult.success();
      }
      failure = context.getValidationFailureMessage();
    } catch (AssertionValidationException e) {
      failure = e.getMessage();
    }
    return Saml2ResponseValidatorResult.failure(new Saml2Error(Saml2ErrorCodes.INVALID_ASSERTION,
        String.format("Invalid assertion [%s]: %s", assertion.getID(), failure)));
  }

  /**
   * Validation parameters of the assertion validator. The issuer and the
   * validity period are checked as by default. The audiences, recipients and InResponseTo of the
   * assertion itself are accepted, so that these checks do not fail; an audience mismatch with the
   * service provider entity ID is logged.
   */
  private static ValidationContext assertionValidationContext(AssertionToken assertionToken) {
    Assertion assertion = assertionToken.getAssertion();
    RelyingPartyRegistration registration = assertionToken.getToken().getRelyingPartyRegistration();

    Set<String> audiences = audiences(assertion);
    if (!audiences.isEmpty() && !audiences.contains(registration.getEntityId())) {
      log.warn("SAML assertion audience {} does not contain the service provider entity ID '{}'",
          audiences, registration.getEntityId());
    }
    audiences.add(registration.getEntityId());

    Set<String> recipients = new HashSet<>();
    recipients.add(registration.getAssertionConsumerServiceLocation());
    String inResponseTo = null;
    if (assertion.getSubject() != null) {
      for (SubjectConfirmation confirmation : assertion.getSubject().getSubjectConfirmations()) {
        SubjectConfirmationData data = confirmation.getSubjectConfirmationData();
        if (data != null) {
          if (data.getRecipient() != null) {
            recipients.add(data.getRecipient());
          }
          if (data.getInResponseTo() != null) {
            inResponseTo = data.getInResponseTo();
          }
        }
      }
    }

    Map<String, Object> params = new HashMap<>();
    params.put(SAML2AssertionValidationParameters.CLOCK_SKEW, CLOCK_SKEW);
    params.put(SAML2AssertionValidationParameters.VALID_ISSUERS,
        Collections.singleton(registration.getAssertingPartyMetadata().getEntityId()));
    params.put(SAML2AssertionValidationParameters.COND_VALID_AUDIENCES, audiences);
    params.put(SAML2AssertionValidationParameters.SC_VALID_RECIPIENTS, recipients);
    if (inResponseTo != null) {
      params.put(SAML2AssertionValidationParameters.SC_VALID_IN_RESPONSE_TO, inResponseTo);
    }
    return new ValidationContext(params);
  }

  private static Set<String> audiences(Assertion assertion) {
    Set<String> audiences = new HashSet<>();
    if (assertion.getConditions() != null) {
      for (AudienceRestriction restriction : assertion.getConditions().getAudienceRestrictions()) {
        for (Audience audience : restriction.getAudiences()) {
          if (audience.getURI() != null) {
            audiences.add(audience.getURI());
          }
        }
      }
    }
    return audiences;
  }
}
