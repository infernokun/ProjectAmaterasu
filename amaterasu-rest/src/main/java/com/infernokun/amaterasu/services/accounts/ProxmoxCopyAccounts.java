package com.infernokun.amaterasu.services.accounts;

import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.services.alt.ProxmoxService;
import com.infernokun.amaterasu.services.entity.lab.CopyLifetimes;
import com.infernokun.amaterasu.utils.PlayerLogins;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Player logins in a copy's VMs cloned from templates tagged accounts, through each VM's guest agent: Linux runs
 * /usr/local/bin/amaterasu-account, Windows amaterasu-account.ps1. The password goes as the command's stdin only.
 * A VM whose agent is not up yet (still booting) is tried again with backoff, up to {@code guestWait}.
 */
@Component
public class ProxmoxCopyAccounts implements CopyAccounts {
    private static final Logger LOGGER = LoggerFactory.getLogger(ProxmoxCopyAccounts.class);
    static final String LINUX_SCRIPT = "/usr/local/bin/amaterasu-account";
    static final String POWERSHELL = "C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe";
    static final String WINDOWS_SCRIPT = "C:\\ProgramData\\Amaterasu\\amaterasu-account.ps1";
    /** Windows (SAM) account names. */
    static final int WINDOWS_MAX_NAME = 20;

    private final ProxmoxService proxmoxService;
    private final Duration guestWait;
    private final Duration commandTimeout;
    private final long firstBackoffMillis;

    public ProxmoxCopyAccounts(ProxmoxService proxmoxService,
                               @Value("${amaterasu.accounts.guest-wait-seconds:90}") long guestWaitSeconds,
                               @Value("${amaterasu.accounts.command-timeout-seconds:120}") long commandTimeoutSeconds,
                               @Value("${amaterasu.accounts.guest-backoff-millis:2000}") long firstBackoffMillis) {
        this.proxmoxService = proxmoxService;
        this.guestWait = Duration.ofSeconds(guestWaitSeconds);
        this.commandTimeout = Duration.ofSeconds(commandTimeoutSeconds);
        this.firstBackoffMillis = firstBackoffMillis;
    }

    @Override
    public boolean supports(LabTracker tracker) {
        return PlayerLogins.vms(tracker);
    }

    /** The copy runs and every VM that takes logins has a guest agent that answered. */
    @Override
    public boolean running(LabTracker tracker) {
        return CopyLifetimes.running(tracker) && PlayerLogins.accountVms(tracker).stream().allMatch(ProxmoxCopyAccounts::up);
    }

    @Override
    public boolean anyRunning(LabTracker tracker) {
        return CopyLifetimes.running(tracker) && PlayerLogins.accountVms(tracker).stream().anyMatch(ProxmoxCopyAccounts::up);
    }

    private static boolean up(ProxmoxVM vm) {
        return "running".equals(vm.getStatus()) && Boolean.TRUE.equals(vm.getReady());
    }

    @Override
    public String notReady(LabTracker tracker) {
        List<String> waiting = PlayerLogins.accountVms(tracker).stream().filter(vm -> !up(vm))
                .map(ProxmoxCopyAccounts::name).toList();
        if (waiting.isEmpty()) {
            return null;
        }
        return String.join(", ", waiting) + (waiting.size() == 1 ? " is" : " are") + " still starting up";
    }

    @Override
    public int maxNameLength(LabTracker tracker) {
        return PlayerLogins.accountVms(tracker).stream().anyMatch(ProxmoxVM::isWindows) ? WINDOWS_MAX_NAME : 32;
    }

    @Override
    public void apply(LabTracker tracker, Action action, String username, String password, String group) {
        apply(tracker, action, username, password, group, PlayerLogins.accountVms(tracker));
    }

    @Override
    public boolean applyReady(LabTracker tracker, Action action, String username, String password, String group) {
        List<ProxmoxVM> all = PlayerLogins.accountVms(tracker);
        List<ProxmoxVM> up = all.stream().filter(ProxmoxCopyAccounts::up).toList();
        apply(tracker, action, username, password, group, up);
        return up.size() == all.size();
    }

    private void apply(LabTracker tracker, Action action, String username, String password, String group,
                       List<ProxmoxVM> vms) {
        RemoteServer node = tracker.getRemoteServer();
        if (node == null || node.getServerType() != ServerType.PROXMOX) {
            throw new Failed("The copy's VMs are not on a Proxmox node");
        }
        String verb = action.name().toLowerCase(Locale.ROOT);
        String stdin = action == Action.ADD ? password + "\n" : null;
        List<String> failed = new ArrayList<>();
        for (ProxmoxVM vm : vms) {
            List<String> command = command(vm, verb, username, action == Action.ADD ? group : null);
            try {
                ProxmoxService.GuestRun run = runWithRetry(node, vm, command, stdin);
                if (run.exitCode() != 0) {
                    failed.add(name(vm) + " (" + lastLine(run.err().isBlank() ? run.out() : run.err()) + ")");
                }
            } catch (ProxmoxService.GuestAgentException e) {
                failed.add(name(vm) + " (" + e.getMessage() + ")");
            }
        }
        if (!failed.isEmpty()) {
            throw new Failed("Could not " + verb + " " + username + " on " + String.join(", ", failed));
        }
    }

    /** The account script's command line in this VM; never the password. */
    static List<String> command(ProxmoxVM vm, String verb, String username, String group) {
        List<String> command = new ArrayList<>();
        if (vm.isWindows()) {
            command.addAll(List.of(POWERSHELL, "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                    "-File", WINDOWS_SCRIPT, verb, username));
            if (group != null) {
                command.addAll(List.of("-Group", group));
            }
        } else {
            command.addAll(List.of(LINUX_SCRIPT, verb, username));
            if (group != null) {
                command.addAll(List.of("--group", group));
            }
        }
        return command;
    }

    private ProxmoxService.GuestRun runWithRetry(RemoteServer node, ProxmoxVM vm, List<String> command, String stdin) {
        long deadline = System.nanoTime() + guestWait.toNanos();
        long backoff = firstBackoffMillis;
        while (true) {
            try {
                return proxmoxService.guestExec(node, vm.getVmid(), command, stdin, commandTimeout);
            } catch (ProxmoxService.GuestAgentException e) {
                long left = deadline - System.nanoTime();
                if (!e.retryable() || left <= 0) {
                    throw e;
                }
                LOGGER.info("Guest agent of VM {} not ready ({}); trying again in {} ms", vm.getVmid(), e.getMessage(), backoff);
                if (!sleep(Math.min(backoff, Math.max(1, left / 1_000_000)))) {
                    throw e;
                }
                backoff = Math.min(backoff * 2, 15_000);
            }
        }
    }

    private static String name(ProxmoxVM vm) {
        return vm.getName() != null ? vm.getName() : "VM " + vm.getVmid();
    }

    private static String lastLine(String output) {
        if (output == null || output.isBlank()) {
            return "no output";
        }
        String[] lines = output.strip().split("\r?\n");
        return lines[lines.length - 1].strip();
    }

    private static boolean sleep(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
