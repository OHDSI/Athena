package com.odysseusinc.athena.service.mail;

import java.util.regex.Pattern;

/** SES does not support SMTPUTF8. Use with @Email so optional empty fields remain valid. */
public final class MailAddress {
    public static final String ASCII = "[ -~]*";
    private static final Pattern SUPPORTED = Pattern.compile(ASCII);

    private MailAddress() {}

    // Previously imported accounts and pending jobs can predate request validation.
    public static void requireSupported(String address) {
        if (address == null || address.isBlank() || !SUPPORTED.matcher(address).matches()) {
            throw new MailFailure.Permanent("UnsupportedAddress");
        }
    }
}
