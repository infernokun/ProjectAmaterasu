package com.infernokun.amaterasu.services.accounts;

import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.repositories.TeamRepository;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.services.alt.HubLdapClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Against a real lldap: AMATERASU_HUB_LDAP=http://127.0.0.1:17170,ldap://127.0.0.1:3890 and
 * AMATERASU_HUB_LDAP_ADMIN_PASSWORD, base dc=event,dc=internal.
 */
@EnabledIfEnvironmentVariable(named = "AMATERASU_HUB_LDAP", matches = ".+")
class HubDirectorySyncLiveTest {
    @Test
    void passwordsGroupsAndRemovalAgainstLldap() {
        String[] urls = System.getenv("AMATERASU_HUB_LDAP").split(",");
        HubLdapClient client = new HubLdapClient(new RestTemplate(), urls[0], urls[1], "dc=event,dc=internal",
                System.getenv("AMATERASU_HUB_LDAP_ADMIN_PASSWORD"));
        Map<String, User> accounts = new LinkedHashMap<>();
        List<Team> siteTeams = new ArrayList<>();
        UserRepository users = mock(UserRepository.class);
        TeamRepository teams = mock(TeamRepository.class);
        when(users.findById(anyString())).thenAnswer(call -> Optional.ofNullable(accounts.get(call.<String>getArgument(0))));
        when(users.findAll()).thenAnswer(call -> new ArrayList<>(accounts.values()));
        when(teams.findByLabIdIsNullOrderByNameAsc()).thenAnswer(call -> new ArrayList<>(siteTeams));
        HubDirectorySync sync = new HubDirectorySync(users, teams, client, "event.internal", Runnable::run);

        String suffix = UUID.randomUUID().toString().substring(0, 6);
        Team red = Team.builder().name("Red " + suffix).build();
        red.setId("red");
        Team blue = Team.builder().name("Blue " + suffix).build();
        blue.setId("blue");
        siteTeams.addAll(List.of(red, blue));
        User ana = new User("Live-" + suffix, "{bcrypt}");
        ana.setId("ana");
        ana.setRole(Role.MEMBER);
        ana.setTeam(red);
        accounts.put(ana.getId(), ana);
        String id = "live-" + suffix;

        sync.onSync(HubSyncEvent.withPassword(ana.getId(), "first-Passw0rd"));
        assertThat(client.canBind(id, "first-Passw0rd")).isTrue();
        assertThat(client.canBind(id, "wrong-Passw0rd")).isFalse();
        assertThat(client.user(id).orElseThrow().groups()).containsExactlyInAnyOrder("players", "team-red-" + suffix);

        sync.onSync(HubSyncEvent.withPassword(ana.getId(), "second-Passw0rd"));
        assertThat(client.canBind(id, "first-Passw0rd")).isFalse();
        assertThat(client.canBind(id, "second-Passw0rd")).isTrue();

        ana.setTeam(blue);
        ana.setRole(Role.FACILITATOR);
        sync.onAccessChanged(PlayerAccessChangedEvent.of(ana.getId()));
        assertThat(client.user(id).orElseThrow().groups())
                .containsExactlyInAnyOrder("players", "event-staff", "team-blue-" + suffix);

        siteTeams.remove(red);
        sync.reconcile();
        assertThat(client.groups()).noneMatch(group -> group.name().equals("team-red-" + suffix));

        accounts.remove(ana.getId());
        sync.onAccessChanged(PlayerAccessChangedEvent.of(ana.getId()));
        assertThat(client.user(id)).isEmpty();
        assertThat(client.user("admin")).isPresent();
    }
}
