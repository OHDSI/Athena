package com.odysseusinc.athena.service.mail;

import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.auth.credentials.ProfileCredentialsProvider;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.profiles.ProfileFile;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ses.SesClient;
import software.amazon.awssdk.services.ses.model.SendRawEmailRequest;

/** Optional HTTPS transport shared by account mail and notifications. */
@Component
@ConditionalOnProperty(name = "athena.ses.transport", havingValue = "https")
public class SesMailSender extends JavaMailSenderImpl implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(SesMailSender.class);
    private final SesClient client;
    private final String from;

    @Autowired
    public SesMailSender(@Value("${athena.ses.credentials-file}") String file,
                         @Value("${athena.ses.profile:athena}") String profile,
                         @Value("${athena.ses.region:us-west-2}") String region,
                         @Value("${athena.ses.from}") String from) {
        this(SesClient.builder().region(Region.of(region))
                .credentialsProvider(ProfileCredentialsProvider.builder().profileName(profile)
                        .profileFile(ProfileFile.builder().type(ProfileFile.Type.CREDENTIALS)
                                .content(Path.of(file)).build()).build())
                .httpClientBuilder(UrlConnectionHttpClient.builder().connectionTimeout(Duration.ofSeconds(5))
                        .socketTimeout(Duration.ofSeconds(10)))
                .overrideConfiguration(c -> c.apiCallTimeout(Duration.ofSeconds(30)))
                .build(), from);
    }

    SesMailSender(SesClient client, String from) {
        MailAddress.requireSupported(from);
        this.client = client;
        this.from = from;
        setDefaultEncoding("UTF-8");
    }

    String from() {
        return from;
    }

    @Override
    protected void doSend(MimeMessage[] messages, Object[] originals) {
        for (MimeMessage message : messages) {
            try {
                message.saveChanges();
                var recipients = Arrays.stream(message.getAllRecipients())
                        .map(address -> ((InternetAddress) address).getAddress()).toList();
                recipients.forEach(MailAddress::requireSupported);
                var raw = new ByteArrayOutputStream();
                message.writeTo(raw, new String[]{"Bcc"});
                client.sendRawEmail(SendRawEmailRequest.builder().source(from).destinations(recipients)
                        .rawMessage(m -> m.data(SdkBytes.fromByteArray(raw.toByteArray()))).build());
                log.info("SES accepted message");
            } catch (Exception e) {
                throw MailFailure.classify(e);
            }
        }
    }

    @Override
    public void close() {
        client.close();
    }
}
