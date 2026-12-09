package net.resheim.timekeeper.server;

import jakarta.mail.Address;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.Flags;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.UIDFolder;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import javax.net.ssl.SSLSocketFactory;

/** Blocking mail operations. Endpoints supply authorized accounts with trusted hosts. */
final class MailTransport {
    private static final int PAGE_SIZE = 30;
    private static final int MAX_BODY_BYTES = 1024 * 1024;
    private static final int MAX_ATTACHMENT_BYTES = 10 * 1024 * 1024;

    record Endpoint(String host, int port, boolean implicitTls, SSLSocketFactory socketFactory) {
        Endpoint(String host, int port, boolean implicitTls) {
            this(host, port, implicitTls, null);
        }
    }

    record Credentials(String username, String secret, boolean oauth) {
        @Override
        public String toString() {
            return "Mail credentials";
        }
    }

    record Mailbox(Endpoint imap, Endpoint smtp, Credentials incoming, Credentials outgoing, String address,
            String sentFolder, boolean saveSentCopy) {}

    record Summary(long uid, String subject, List<String> from, Instant received, boolean unread) {}
    record Page(long uidValidity, List<Summary> messages, Integer nextOffset) {}
    record Attachment(String index, String name) {}
    record Detail(Summary summary, String text, boolean html, boolean truncated, List<Attachment> attachments,
            String replyTo) {
        @Override
        public String toString() {
            return "Mail message";
        }
    }

    static void verifyIncoming(Mailbox account) {
        read(account, "INBOX", (folder, uids) -> null);
    }

    static void verifyOutgoing(Mailbox account) {
        var endpoint = account.smtp();
        try (var transport = session("smtp", endpoint, account.outgoing()).getTransport("smtp")) {
            var credentials = account.outgoing();
            transport.connect(endpoint.host(), endpoint.port(), credentials.username(), credentials.secret());
        } catch (MessagingException failure) {
            throw connectionFailure(failure);
        }
    }

    static Page list(Mailbox account, String folderName, int offset) {
        if (offset < 0) throw ApiFailure.validation();
        return read(account, folderName, (folder, uids) -> {
            int last = folder.getMessageCount() - offset;
            if (last <= 0) return new Page(uids.getUIDValidity(), List.of(), null);
            int first = Math.max(1, last - PAGE_SIZE + 1);
            var messages = folder.getMessages(first, last);
            var fetch = new jakarta.mail.FetchProfile();
            fetch.add(jakarta.mail.FetchProfile.Item.ENVELOPE);
            fetch.add(jakarta.mail.FetchProfile.Item.FLAGS);
            fetch.add(UIDFolder.FetchProfileItem.UID);
            folder.fetch(messages, fetch);
            var summaries = new ArrayList<Summary>(messages.length);
            for (int index = messages.length - 1; index >= 0; index--) {
                summaries.add(summary(uids, messages[index]));
            }
            return new Page(uids.getUIDValidity(), summaries, first == 1 ? null : offset + messages.length);
        });
    }

    static Detail detail(Mailbox account, String folderName, long validity, long uid) {
        return read(account, folderName, (folder, uids) -> {
            var message = message(uids, validity, uid);
            var parts = MailTextPart.scan(message);
            var attachments = parts.attachments().stream().map(part -> new Attachment(part.index(), part.name())).toList();
            var body = parts.plain() == null ? parts.html() : parts.plain();
            Address[] replyAddresses = message.getReplyTo();
            String replyTo = Arrays.stream(replyAddresses == null ? new Address[0] : replyAddresses)
                .filter(InternetAddress.class::isInstance)
                .map(address -> ((InternetAddress) address).getAddress()).findFirst().orElse("");
            if (body == null) return new Detail(summary(uids, message), "", false, false, attachments, replyTo);
            try (var stream = body.getInputStream()) {
                byte[] bytes = stream.readNBytes(MAX_BODY_BYTES + 1);
                String text = new String(bytes, 0, Math.min(bytes.length, MAX_BODY_BYTES),
                    MailTextPart.charset(body));
                return new Detail(summary(uids, message), text, body == parts.html(),
                    bytes.length > MAX_BODY_BYTES, attachments, replyTo);
            }
        });
    }

    static byte[] attachment(Mailbox account, String folderName, long validity, long uid, String index) {
        return read(account, folderName, (folder, uids) -> {
            var message = message(uids, validity, uid);
            var attachment = MailTextPart.scan(message).attachments().stream()
                .filter(item -> item.index().equals(index)).findFirst().orElseThrow(ApiFailure::notFound);
            try (var stream = attachment.part().getInputStream()) {
                byte[] bytes = stream.readNBytes(MAX_ATTACHMENT_BYTES + 1);
                if (bytes.length > MAX_ATTACHMENT_BYTES) throw new ApiFailure(413, "MAIL_ATTACHMENT_TOO_LARGE");
                return bytes;
            }
        });
    }

    record Reply(String folder, long validity, long uid) {}
    private record ThreadHeaders(String parent, String references) {}

    private static Message message(UIDFolder uids, long validity, long uid) throws MessagingException {
        if (uids.getUIDValidity() != validity) throw new ApiFailure(409, "MAIL_FOLDER_CHANGED");
        var message = uids.getMessageByUID(uid);
        if (message == null) throw ApiFailure.notFound();
        return message;
    }

    private static String messageIds(String[] values) {
        if (values == null || values.length == 0) return "";
        var matches = java.util.regex.Pattern.compile("<[^<>\\s\\p{Cntrl}]{1,250}>").matcher(values[0]);
        var ids = new ArrayList<String>();
        while (ids.size() < 20 && matches.find()) ids.add(matches.group());
        return String.join(" ", ids);
    }

    static boolean send(Mailbox account, String recipients, String subject, String markdown, boolean richText, Reply reply) {
        var endpoint = account.smtp();
        var credentials = account.outgoing();
        var session = session("smtp", endpoint, credentials);
        ThreadHeaders thread = reply == null ? null : read(account, reply.folder(), (folder, uids) -> {
            var source = message(uids, reply.validity(), reply.uid());
            return new ThreadHeaders(messageIds(source.getHeader("Message-ID")), messageIds(source.getHeader("References")));
        });
        MimeMessage message;
        try {
            message = new MimeMessage(session);
            message.setFrom(new InternetAddress(account.address(), true));
            var addresses = InternetAddress.parse(recipients, true);
            if (addresses.length == 0 || addresses.length > 100) throw ApiFailure.validation();
            for (var address : addresses) {
                if (address.isGroup()) throw ApiFailure.validation();
                address.validate();
            }
            message.setRecipients(Message.RecipientType.TO, addresses);
            message.setSubject(subject, StandardCharsets.UTF_8.name());
            if (thread != null && !thread.parent().isEmpty()) {
                message.setHeader("In-Reply-To", thread.parent());
                String references = (thread.references() + " " + thread.parent()).strip();
                message.setHeader("References", jakarta.mail.internet.MimeUtility.fold(12, references));
            }
            message.setSentDate(java.util.Date.from(Instant.now()));
            OutgoingMailBody.apply(message, markdown, richText);
            message.saveChanges();
        } catch (MessagingException failure) {
            throw ApiFailure.validation();
        }

        boolean submitting = false;
        boolean accepted = false;
        try (var transport = session.getTransport("smtp")) {
            transport.connect(endpoint.host(), endpoint.port(), credentials.username(), credentials.secret());
            submitting = true;
            transport.sendMessage(message, message.getAllRecipients());
            accepted = true;
        } catch (MessagingException failure) {
            if (!accepted) {
                if (submitting) throw new ApiFailure(502, "MAIL_SEND_UNCERTAIN");
                throw connectionFailure(failure);
            }
        }
        if (!account.saveSentCopy()) return true;
        return appendSent(account, message);
    }

    private static boolean appendSent(Mailbox account, MimeMessage message) {
        var endpoint = account.imap();
        var credentials = account.incoming();
        boolean appended = false;
        try (var store = session("imap", endpoint, credentials).getStore("imap")) {
            store.connect(endpoint.host(), endpoint.port(), credentials.username(), credentials.secret());
            var folder = store.getFolder(account.sentFolder());
            if (!folder.exists()) return false;
            folder.appendMessages(new Message[]{message});
            appended = true;
        } catch (MessagingException failure) {
            return appended;
        }
        return true;
    }

    private static Session session(String protocol, Endpoint endpoint, Credentials credentials) {
        String prefix = "mail." + protocol + ".";
        var properties = new Properties();
        properties.setProperty(prefix + "ssl.enable", Boolean.toString(endpoint.implicitTls()));
        properties.setProperty(prefix + "ssl.checkserveridentity", "true");
        if (endpoint.socketFactory() != null) {
            properties.put(prefix + "ssl.socketFactory", endpoint.socketFactory());
            properties.setProperty(prefix + "socketFactory.fallback", "false");
        }
        properties.setProperty(prefix + "starttls.enable", Boolean.toString(!endpoint.implicitTls()));
        properties.setProperty(prefix + "starttls.required", Boolean.toString(!endpoint.implicitTls()));
        properties.setProperty(prefix + "connectiontimeout", "5000");
        properties.setProperty(prefix + "timeout", "10000");
        properties.setProperty(prefix + "writetimeout", "10000");
        if (credentials.oauth()) properties.setProperty(prefix + "auth.mechanisms", "XOAUTH2");
        if (protocol.equals("smtp")) properties.setProperty(prefix + "auth", "true");
        if (protocol.equals("imap")) properties.setProperty(prefix + "peek", "true");
        return Session.getInstance(properties);
    }

    private static <T> T read(Mailbox account, String folderName, MailReader<T> operation) {
        var endpoint = account.imap();
        var credentials = account.incoming();
        try (var store = session("imap", endpoint, credentials).getStore("imap")) {
            store.connect(endpoint.host(), endpoint.port(), credentials.username(), credentials.secret());
            var folder = store.getFolder(folderName);
            if (credentials.oauth() && folderName.equals(account.sentFolder()) && !folder.exists()) {
                for (var candidate : store.getDefaultFolder().list("*")) {
                    if (candidate instanceof org.eclipse.angus.mail.imap.IMAPFolder imap
                        && Arrays.stream(imap.getAttributes()).anyMatch("\\Sent"::equalsIgnoreCase)) {
                        folder = candidate;
                        break;
                    }
                }
            }
            if (!folder.exists()) throw ApiFailure.notFound();
            if (!(folder instanceof UIDFolder uids)) throw new ApiFailure(502, "MAIL_FOLDER_UNSUPPORTED");
            folder.open(Folder.READ_ONLY);
            try {
                return operation.read(folder, uids);
            } finally {
                if (folder.isOpen()) folder.close(false);
            }
        } catch (MessagingException failure) {
            throw connectionFailure(failure);
        } catch (IOException failure) {
            throw new ApiFailure(502, "MAIL_MESSAGE_UNAVAILABLE");
        }
    }

    private static Summary summary(UIDFolder uids, Message message) throws MessagingException {
        Address[] from = message.getFrom();
        var received = message.getReceivedDate();
        return new Summary(uids.getUID(message), message.getSubject(),
            from == null ? List.of() : Arrays.stream(from).map(Address::toString).toList(),
            received == null ? null : received.toInstant(), !message.isSet(Flags.Flag.SEEN));
    }

    private static ApiFailure connectionFailure(MessagingException failure) {
        return failure instanceof AuthenticationFailedException
            ? new ApiFailure(422, "MAIL_AUTHENTICATION_FAILED")
            : new ApiFailure(502, "MAIL_CONNECTION_FAILED");
    }

    @FunctionalInterface
    private interface MailReader<T> {
        T read(Folder folder, UIDFolder uids) throws MessagingException, IOException;
    }

    private MailTransport() {}
}
