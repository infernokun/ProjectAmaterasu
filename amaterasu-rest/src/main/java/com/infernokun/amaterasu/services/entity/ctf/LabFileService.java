package com.infernokun.amaterasu.services.entity.ctf;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.exceptions.ResourceNotFoundException;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntity;
import com.infernokun.amaterasu.models.entities.ctf.LabFile;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.RoomUser;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.LabFileView;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomOverview.ChallengeState;
import com.infernokun.amaterasu.models.enums.LabPhase;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.repositories.ctf.LabFileRepository;
import com.infernokun.amaterasu.repositories.ctf.RoomUserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.OutputStream;
import java.time.Instant;
import java.time.LocalDateTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** Files players download from a lab. Uploading a name that exists replaces that file. */
@Service
@RequiredArgsConstructor
public class LabFileService {
    private static final int MAX_NAME = 200;
    /** Bytes read from the database at a time when a file is downloaded. */
    static final int CHUNK = 4 * 1024 * 1024;

    private final LabFileRepository labFileRepository;
    private final CTFEntityService ctfEntityService;
    private final CTFAnswerService ctfAnswerService;
    private final RoomUserRepository roomUserRepository;
    private final UserRepository userRepository;
    private final CurrentUser currentUser;

    public List<LabFileView> list(String roomId) {
        return labFileRepository.listByRoom(roomId);
    }

    /**
     * The lab's files the viewer may see. Authors and staff see all of them; players none before the lab opens, then
     * the files no question names and those named by a question that shows them its details (released, prerequisites
     * met), as the lab's overview does.
     */
    @Transactional(readOnly = true)
    public List<LabFileView> visible(Room room, String viewerId) {
        List<LabFileView> files = labFileRepository.listByRoom(room.getId());
        if (currentUser.isAuthenticated() && currentUser.canSeeAdminScenario(room)) {
            return files;
        }
        if (room.phaseAt(Instant.now()) == LabPhase.UPCOMING || files.isEmpty()) {
            return List.of();
        }
        List<CTFEntity> questions = ctfEntityService.findCTFEntitiesByRoomId(room.getId());
        Set<String> named = questions.stream().flatMap(question -> names(question).stream()).collect(Collectors.toSet());
        List<CTFEntity> playable = RoomPlayService.playable(questions);
        Set<String> playableIds = playable.stream().map(CTFEntity::getId).collect(Collectors.toSet());
        Set<String> solved = solvedBy(room, viewerId);
        LocalDateTime now = LocalDateTime.now();
        Set<String> open = playable.stream()
                .filter(question -> RoomPlayService.stateOf(question, now) != ChallengeState.LOCKED
                        && Prerequisites.unmet(question, solved, playableIds).isEmpty())
                .flatMap(question -> names(question).stream())
                .collect(Collectors.toSet());
        return files.stream().filter(file -> !named.contains(file.name()) || open.contains(file.name())).toList();
    }

    private Set<String> solvedBy(Room room, String viewerId) {
        if (viewerId == null) {
            return Set.of();
        }
        RoomUser seat = roomUserRepository.findByUserIdAndRoomIds(viewerId, List.of(room.getId())).stream().findFirst()
                .orElseGet(() -> {
                    User user = userRepository.findById(viewerId).orElse(null);
                    return user == null ? null : RoomUser.builder().user(user).room(room).build();
                });
        return seat == null ? Set.of() : ctfAnswerService.solvedIds(seat, room);
    }

    private static List<String> names(CTFEntity question) {
        return question.getAttachments() == null ? List.of()
                : question.getAttachments().stream().filter(Objects::nonNull).toList();
    }

    /** Copies a file's bytes to {@code out} a chunk at a time, so a large file is never held in memory whole. */
    public void write(String fileId, long size, OutputStream out) throws IOException {
        for (long start = 0; start < size; start += CHUNK) {
            byte[] chunk = labFileRepository.chunk(fileId, start + 1, (int) Math.min(CHUNK, size - start));
            if (chunk == null || chunk.length == 0) {
                break;
            }
            out.write(chunk);
        }
        out.flush();
    }

    @Transactional
    public LabFileView upload(Room room, MultipartFile file, String name) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("Choose a file to upload");
        }
        if (file.getSize() > LabFile.MAX_BYTES) {
            throw new IllegalArgumentException("Files can be up to " + LabFile.MAX_BYTES / (1024 * 1024) + " MB");
        }
        String clean = cleanName(name != null && !name.isBlank() ? name : file.getOriginalFilename());
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new IllegalStateException("The upload could not be read", e);
        }
        LabFile stored = labFileRepository.findByRoomIdAndName(room.getId(), clean)
                .orElseGet(() -> LabFile.builder().room(room).name(clean).build());
        stored.setData(bytes);
        stored.setSize(bytes.length);
        stored.setContentType(file.getContentType() == null || file.getContentType().isBlank()
                ? "application/octet-stream" : file.getContentType());
        stored.setSha256(sha256(bytes));
        stored.setUpdatedAt(java.time.LocalDateTime.now());
        LabFile saved = labFileRepository.save(stored);
        return view(saved);
    }

    @Transactional(readOnly = true)
    public LabFile download(String roomId, String fileId) {
        return labFileRepository.findById(fileId)
                .filter(file -> file.getRoom().getId().equals(roomId))
                .orElseThrow(() -> new ResourceNotFoundException("File not found in this lab"));
    }

    @Transactional
    public LabFileView delete(String roomId, String fileId) {
        LabFile file = download(roomId, fileId);
        labFileRepository.delete(file);
        return view(file);
    }

    @Transactional
    public void deleteAll(String roomId) {
        labFileRepository.deleteByRoomId(roomId);
    }

    /** A relative path with plain segments: no leading slash, no "..", no control characters. */
    static String cleanName(String raw) {
        String name = raw == null ? "" : raw.replace('\\', '/').trim();
        name = name.replaceAll("/+", "/").replaceAll("^/+|/+$", "");
        if (name.isEmpty() || name.length() > MAX_NAME || name.chars().anyMatch(c -> c < 32 || c == 127)) {
            throw new IllegalArgumentException("Give the file a name of up to " + MAX_NAME + " characters");
        }
        for (String part : name.split("/")) {
            if (part.equals(".") || part.equals("..")) {
                throw new IllegalArgumentException("File names cannot contain . or .. folders");
            }
        }
        return name;
    }

    private static LabFileView view(LabFile file) {
        return new LabFileView(file.getId(), file.getName(), file.getContentType(), file.getSize(), file.getSha256());
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
