package com.odysseusinc.athena.service.mail;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mail.MailSendException;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.services.ses.SesClient;
import software.amazon.awssdk.services.ses.model.SendRawEmailRequest;
import software.amazon.awssdk.services.ses.model.SesException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SesMailSenderTest {
    private static final String FROM = "sender@example.org";
    private final SesClient client = mock(SesClient.class);
    private final SesMailSender sender = new SesMailSender(client, FROM);

    @Test void accountMailKeepsUtf8ContentAndPlusAddresses() throws Exception {
        var templates = mock(MailContentBuilder.class);
        when(templates.build(anyString(), anyMap())).thenReturn("<p>Olá</p>");
        var mail = new AccountMail("", 0, "", "", FROM, templates, Optional.of(sender));
        var recipient = new AccountMail.Recipient("test+tag@example.org", "Zoë");
        var link = URI.create("https://example.org/auth/confirm-email#token=synthetic");
        mail.sendConfirmation(recipient, link);
        mail.sendPasswordReset(recipient, link);
        var request = ArgumentCaptor.forClass(SendRawEmailRequest.class);
        verify(client, times(2)).sendRawEmail(request.capture());
        for (var sent : request.getAllValues()) {
            assertEquals(List.of(recipient.email()), sent.destinations());
            assertEquals(FROM, sent.source());
            assertTrue(mime(sent).getContentType().contains("multipart/mixed"));
        }
    }

    private MimeMessage mime(SendRawEmailRequest sent) throws Exception {
        return new MimeMessage(Session.getInstance(new Properties()), sent.rawMessage().data().asInputStream());
    }

    @Test void notificationsHideBlindRecipientsAndUseVerifiedSender() throws Exception {
        var notifications = new EmailSenderService(sender, "Athena", "different@example.org");
        notifications.sendAsync("Share", "Test", EmailRecipients.builder()
                .to(List.of("a@example.org")).bcc(List.of("b@example.org")).build()).join();
        var request = ArgumentCaptor.forClass(SendRawEmailRequest.class);
        verify(client).sendRawEmail(request.capture());
        assertEquals(List.of("a@example.org", "b@example.org"), request.getValue().destinations());
        var message = mime(request.getValue());
        assertNull(message.getHeader("Bcc"));
        assertTrue(message.getFrom()[0].toString().contains(FROM));
    }

    @Test void onlyKnownCodesAreReportedAndPermanentErrorsAreNotRetried() {
        var notifications = new EmailSenderService(sender, "Athena", FROM);
        var recipient = EmailRecipients.builder().to(List.of("private@example.org")).build();
        for (String code : List.of("MessageRejected", "Throttling", "private@example.org")) {
            SesException error = (SesException) SesException.builder().statusCode(400)
                    .awsErrorDetails(AwsErrorDetails.builder().errorCode(code).build())
                    .message("private@example.org#token=private").build();
            doThrow(error).when(client).sendRawEmail(any(SendRawEmailRequest.class));
            var failure = assertThrows(MailFailure.class, () -> notifications.sendAsync("Private", "private", recipient));
            assertEquals(code.equals("MessageRejected"), failure instanceof MailFailure.Permanent);
            assertEquals("SES HTTP 400 " + (code.contains("@") ? "UnknownError" : code), failure.getMessage());
            assertNull(failure.getCause());
        }
    }

    @Test void handlesNestedSmtpFailuresWithoutLeakingRecipient() {
        for (int status : new int[]{450, 550}) {
            var smtp = new SMTPAddressFailedException(null, "RCPT", status, "private@example.org");
            var failure = MailFailure.classify(new MailSendException(Map.of("message", smtp)));
            assertEquals(status == 550, failure instanceof MailFailure.Permanent);
            assertEquals("SMTP " + status, failure.getMessage());
        }
    }
}
