package com.odysseusinc.athena.service.mail;

import jakarta.mail.internet.AddressException;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.eclipse.angus.mail.smtp.SMTPSendFailedException;
import org.springframework.mail.MailSendException;
import software.amazon.awssdk.services.ses.model.SesException;

/** Only fixed codes and numeric statuses may reach logs or notification templates. */
public class MailFailure extends MailSendException {
    private MailFailure(String code) {
        super(code);
    }

    public static final class Permanent extends MailFailure {
        Permanent(String code) {
            super(code);
        }
    }

    public static MailFailure classify(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof MailFailure known) return known;
            if (cause instanceof SesException ses) return classifySes(ses);
            if (cause instanceof AddressException) return new Permanent("InvalidAddress");
            if (cause instanceof SMTPAddressFailedException address) return smtp(address.getReturnCode());
            if (cause instanceof SMTPSendFailedException send) return smtp(send.getReturnCode());
            if (cause instanceof MailSendException mail && mail.getMessageExceptions().length == 1) {
                return classify(mail.getMessageExceptions()[0]);
            }
        }
        return new MailFailure("DeliveryError");
    }

    private static MailFailure smtp(int status) {
        String code = "SMTP " + status;
        return status >= 500 && status < 600 ? new Permanent(code) : new MailFailure(code);
    }

    private static MailFailure classifySes(SesException ses) {
        var details = ses.awsErrorDetails();
        String code = details == null ? null : details.errorCode();
        String status = "SES HTTP " + ses.statusCode() + " ";
        // SES throttling may return HTTP 400. Never classify by HTTP 4xx alone.
        return switch (code) {
            case "MessageRejected", "AccessDenied", "AccessDeniedException", "InvalidClientTokenId",
                 "SignatureDoesNotMatch", "InvalidParameterValue", "InvalidParameter", "ValidationError",
                 "MailFromDomainNotVerified", "MailFromDomainNotVerifiedException",
                 "ConfigurationSetDoesNotExist", "ConfigurationSetDoesNotExistException" ->
                    new Permanent(status + code);
            case "Throttling", "ThrottlingException", "TooManyRequestsException", "ServiceUnavailable",
                 "InternalFailure", "RequestTimeout",
                 "AccountSendingPaused", "ConfigurationSetSendingPaused", "ExpiredToken" -> new MailFailure(status + code);
            case null, default -> new MailFailure(status + "UnknownError");
        };
    }
}
