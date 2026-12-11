package com.infernokun.amaterasu.services.alt;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import javax.naming.AuthenticationException;
import javax.naming.Context;
import javax.naming.NamingException;
import javax.naming.directory.InitialDirContext;
import javax.naming.ldap.ExtendedRequest;
import javax.naming.ldap.ExtendedResponse;
import javax.naming.ldap.InitialLdapContext;
import javax.naming.ldap.LdapContext;
import javax.naming.ldap.Rdn;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Hashtable;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Talks to the event's lldap directory: users and groups over its GraphQL API as the built-in admin, passwords over
 * LDAP (RFC 3062 Password Modify), since lldap keeps only OPAQUE hashes and GraphQL cannot set one. Passwords and
 * tokens never appear in messages.
 */
@Service
public class HubLdapClient {
    private static final String PASSWORD_MODIFY = "1.3.6.1.4.1.4203.1.11.1";
    private static final String ADMIN = "admin";
    private static final int TIMEOUT_MS = 10_000;

    private final RestTemplate http;
    private final ObjectMapper mapper = new ObjectMapper();
    private final String httpUrl;
    private final String ldapUrl;
    private final String baseDn;
    private final String adminPassword;
    private volatile String token;

    /** A directory user; groups by name. */
    public record DirectoryUser(String id, String email, String displayName, Set<String> groups) {
    }

    /** A directory group; members by user id. */
    public record DirectoryGroup(int id, String name, Set<String> members) {
    }

    public static class HubLdapException extends RuntimeException {
        public HubLdapException(String message) {
            super(message);
        }

        public boolean notFound() {
            return getMessage() != null && getMessage().contains("not found");
        }

        public boolean emailTaken() {
            return getMessage() != null && getMessage().contains("lowercase_email");
        }

        /** lldap did not answer at all (down, restarting, timed out), as opposed to refusing a change. */
        public boolean unreachable() {
            return getMessage() != null && getMessage().startsWith("Could not reach");
        }
    }

    @Autowired
    public HubLdapClient(@Value("${amaterasu.hub-ldap.http-url:http://hub-ldap:17170}") String httpUrl,
                         @Value("${amaterasu.hub-ldap.ldap-url:ldap://hub-ldap:3890}") String ldapUrl,
                         @Value("${amaterasu.hub-ldap.base-dn:dc=event,dc=internal}") String baseDn,
                         @Value("${amaterasu.hub-ldap.admin-password:}") String adminPassword) {
        this(restTemplate(), httpUrl, ldapUrl, baseDn, adminPassword);
    }

    public HubLdapClient(RestTemplate http, String httpUrl, String ldapUrl, String baseDn, String adminPassword) {
        this.http = http;
        this.httpUrl = httpUrl.replaceAll("/+$", "");
        this.ldapUrl = ldapUrl;
        this.baseDn = baseDn;
        this.adminPassword = adminPassword;
    }

    private static RestTemplate restTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofMillis(TIMEOUT_MS));
        factory.setReadTimeout(Duration.ofMillis(TIMEOUT_MS));
        return new RestTemplate(factory);
    }

    public boolean configured() {
        return adminPassword != null && !adminPassword.isBlank();
    }

    // --- GraphQL -------------------------------------------------------------------------------------------------

    private String login() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ObjectNode body = mapper.createObjectNode().put("username", ADMIN).put("password", adminPassword);
        try {
            String answer = http.postForObject(httpUrl + "/auth/simple/login", new HttpEntity<>(body.toString(), headers),
                    String.class);
            String issued = answer == null ? null : mapper.readTree(answer).path("token").asText(null);
            if (issued == null) {
                throw new HubLdapException("lldap login gave no token");
            }
            return issued;
        } catch (HttpStatusCodeException e) {
            throw new HubLdapException("lldap login failed with HTTP " + e.getStatusCode().value()
                    + ". Is HUB_LDAP_ADMIN_PASSWORD lldap's admin password?");
        } catch (RestClientException e) {
            throw new HubLdapException("Could not reach lldap at " + httpUrl + ": " + e.getMostSpecificCause().getMessage());
        } catch (IOException e) {
            throw new HubLdapException("lldap login sent an unreadable answer");
        }
    }

    JsonNode graphql(String query, Map<String, Object> variables) {
        String current = token;
        if (current == null) {
            current = token = login();
        }
        try {
            return post(current, query, variables);
        } catch (HttpStatusCodeException e) {
            if (e.getStatusCode().value() != 401) {
                throw new HubLdapException("lldap answered HTTP " + e.getStatusCode().value());
            }
            // Expired token
            token = login();
            try {
                return post(token, query, variables);
            } catch (HttpStatusCodeException again) {
                throw new HubLdapException("lldap answered HTTP " + again.getStatusCode().value());
            }
        }
    }

    private JsonNode post(String bearer, String query, Map<String, Object> variables) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        ObjectNode body = mapper.createObjectNode().put("query", query);
        body.set("variables", mapper.valueToTree(variables == null ? Map.of() : variables));
        try {
            String answer = http.postForObject(httpUrl + "/api/graphql", new HttpEntity<>(body.toString(), headers),
                    String.class);
            JsonNode node = mapper.readTree(answer == null ? "{}" : answer);
            JsonNode errors = node.path("errors");
            if (errors.isArray() && !errors.isEmpty()) {
                throw new HubLdapException(errors.get(0).path("message").asText("lldap error"));
            }
            return node.path("data");
        } catch (HttpStatusCodeException e) {
            throw e;
        } catch (RestClientException e) {
            throw new HubLdapException("Could not reach lldap at " + httpUrl + ": " + e.getMostSpecificCause().getMessage());
        } catch (IOException e) {
            throw new HubLdapException("lldap sent an unreadable answer");
        }
    }

    public Optional<DirectoryUser> user(String id) {
        try {
            JsonNode user = graphql("query($id: String!) { user(userId: $id) { id email displayName groups { displayName } } }",
                    Map.of("id", id)).path("user");
            return user.isObject() ? Optional.of(user(user)) : Optional.empty();
        } catch (HubLdapException e) {
            if (e.notFound()) {
                return Optional.empty();
            }
            throw e;
        }
    }

    public List<DirectoryUser> users() {
        List<DirectoryUser> out = new ArrayList<>();
        graphql("{ users { id email displayName groups { displayName } } }", null).path("users")
                .forEach(node -> out.add(user(node)));
        return out;
    }

    private static DirectoryUser user(JsonNode node) {
        Set<String> groups = new LinkedHashSet<>();
        node.path("groups").forEach(group -> groups.add(group.path("displayName").asText()));
        return new DirectoryUser(node.path("id").asText(), node.path("email").asText(""),
                node.path("displayName").asText(""), groups);
    }

    public List<DirectoryGroup> groups() {
        List<DirectoryGroup> out = new ArrayList<>();
        graphql("{ groups { id displayName users { id } } }", null).path("groups").forEach(node -> {
            Set<String> members = new LinkedHashSet<>();
            node.path("users").forEach(member -> members.add(member.path("id").asText()));
            out.add(new DirectoryGroup(node.path("id").asInt(), node.path("displayName").asText(), members));
        });
        return out;
    }

    public void createUser(String id, String email, String displayName) {
        graphql("mutation($u: CreateUserInput!) { createUser(user: $u) { id } }",
                Map.of("u", Map.of("id", id, "email", email, "displayName", displayName)));
    }

    public void updateUser(String id, String email, String displayName) {
        graphql("mutation($u: UpdateUserInput!) { updateUser(user: $u) { ok } }",
                Map.of("u", Map.of("id", id, "email", email, "displayName", displayName)));
    }

    public void deleteUser(String id) {
        graphql("mutation($id: String!) { deleteUser(userId: $id) { ok } }", Map.of("id", id));
    }

    public int createGroup(String name) {
        return graphql("mutation($name: String!) { createGroup(name: $name) { id } }", Map.of("name", name))
                .path("createGroup").path("id").asInt();
    }

    public void deleteGroup(int groupId) {
        graphql("mutation($g: Int!) { deleteGroup(groupId: $g) { ok } }", Map.of("g", groupId));
    }

    public void addToGroup(String id, int groupId) {
        graphql("mutation($id: String!, $g: Int!) { addUserToGroup(userId: $id, groupId: $g) { ok } }",
                Map.of("id", id, "g", groupId));
    }

    public void removeFromGroup(String id, int groupId) {
        graphql("mutation($id: String!, $g: Int!) { removeUserFromGroup(userId: $id, groupId: $g) { ok } }",
                Map.of("id", id, "g", groupId));
    }

    // --- LDAP ----------------------------------------------------------------------------------------------------

    String dn(String id) {
        return "uid=" + Rdn.escapeValue(id) + ",ou=people," + baseDn;
    }

    private Hashtable<String, String> env(String dn, String password) {
        Hashtable<String, String> env = new Hashtable<>();
        env.put(Context.INITIAL_CONTEXT_FACTORY, "com.sun.jndi.ldap.LdapCtxFactory");
        env.put(Context.PROVIDER_URL, ldapUrl);
        env.put(Context.SECURITY_AUTHENTICATION, "simple");
        env.put(Context.SECURITY_PRINCIPAL, dn);
        env.put(Context.SECURITY_CREDENTIALS, password);
        env.put("com.sun.jndi.ldap.connect.timeout", String.valueOf(TIMEOUT_MS));
        env.put("com.sun.jndi.ldap.read.timeout", String.valueOf(TIMEOUT_MS));
        return env;
    }

    /** Sets a user's password as the admin, with the LDAP Password Modify extended operation. */
    public void setPassword(String id, String password) {
        LdapContext context = null;
        try {
            context = new InitialLdapContext(env(dn(ADMIN), adminPassword), null);
            context.extendedOperation(new PasswordModify(dn(id), password));
        } catch (NamingException e) {
            throw new HubLdapException("Could not set the password of " + id + " in lldap: " + e.getClass().getSimpleName());
        } finally {
            close(context);
        }
    }

    /** Whether the user can bind with this password; false for a wrong one. */
    public boolean canBind(String id, String password) {
        // An empty password is an anonymous bind, which succeeds
        if (password == null || password.isEmpty()) {
            return false;
        }
        InitialDirContext context = null;
        try {
            context = new InitialDirContext(env(dn(id), password));
            return true;
        } catch (AuthenticationException e) {
            return false;
        } catch (NamingException e) {
            throw new HubLdapException("Could not reach lldap at " + ldapUrl + ": " + e.getClass().getSimpleName());
        } finally {
            close(context);
        }
    }

    private static void close(javax.naming.directory.DirContext context) {
        if (context != null) {
            try {
                context.close();
            } catch (NamingException ignored) {
                // Closing only
            }
        }
    }

    /** PasswdModifyRequestValue ::= SEQUENCE { userIdentity [0], newPasswd [2] } */
    static final class PasswordModify implements ExtendedRequest {
        private final byte[] value;

        PasswordModify(String dn, String password) {
            ByteArrayOutputStream fields = new ByteArrayOutputStream();
            fields.writeBytes(tlv(0x80, dn.getBytes(StandardCharsets.UTF_8)));
            fields.writeBytes(tlv(0x82, password.getBytes(StandardCharsets.UTF_8)));
            value = tlv(0x30, fields.toByteArray());
        }

        static byte[] tlv(int tag, byte[] content) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(tag);
            int length = content.length;
            if (length < 0x80) {
                out.write(length);
            } else if (length < 0x100) {
                out.write(0x81);
                out.write(length);
            } else {
                out.write(0x82);
                out.write(length >> 8);
                out.write(length & 0xff);
            }
            out.writeBytes(content);
            return out.toByteArray();
        }

        @Override
        public String getID() {
            return PASSWORD_MODIFY;
        }

        @Override
        public byte[] getEncodedValue() {
            return value;
        }

        @Override
        public ExtendedResponse createExtendedResponse(String id, byte[] berValue, int offset, int length) {
            return new ExtendedResponse() {
                @Override
                public String getID() {
                    return id;
                }

                @Override
                public byte[] getEncodedValue() {
                    return berValue;
                }
            };
        }
    }
}
