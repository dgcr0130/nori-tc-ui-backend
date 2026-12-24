package com.nori.tc.ui.adapters.gitlab;

import com.nori.tc.ui.adapters.gitlab.GitlabClient.Access;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 프로젝트 하나의 코드 원문을 메모리에 들고, 브랜치가 새 커밋을 가리킬 때만 다시 받습니다. */
final class GitlabRepository {
    private static final Logger log = LoggerFactory.getLogger(GitlabRepository.class);

    private final GitlabProject project;
    private final GitlabClient client;
    private final Clock clock;
    private final ReentrantLock receiving = new ReentrantLock();
    private volatile SourceArchive held;

    GitlabRepository(final GitlabProject project, final GitlabClient client, final Clock clock) {
        this.project = project;
        this.client = client;
        this.clock = clock;
    }

    String name() {
        return project.repository();
    }

    /** 브랜치가 지금 가리키는 커밋의 원문입니다. 커밋을 확인하지 못하면 들고 있던 원문도 쓰지 않습니다. */
    SourceArchive current(final Access access) throws InterruptedException {
        String commit = client.commit(project, access);
        var archive = held;
        if (archive != null && archive.commit().equals(commit)) return archive;
        // 같은 원문을 두 번 받지 않도록 먼저 온 검색이 받는 동안 기다립니다.
        long left = Duration.between(clock.instant(), access.deadline()).toNanos();
        if (!receiving.tryLock(left, TimeUnit.NANOSECONDS)) throw late();
        try {
            archive = held;
            if (archive != null && archive.commit().equals(commit)) return archive;
            archive = SourceArchive.read(commit, client.archive(project, commit, access), () -> {
                if (!clock.instant().isBefore(access.deadline())) throw late();
            });
            held = archive;
            log.info("AI_CODE_SOURCE_LOADED. repository={}, commit={}, files={}, bytes={}, oversizedFiles={}", name(), commit,
                    archive.files().size(), archive.files().values().stream().mapToLong(file -> file.length).sum(), archive.skipped());
            return archive;
        } finally {
            receiving.unlock();
        }
    }

    private static GitlabReadException late() {
        return new GitlabReadException(true, "기한이 지났습니다.", null);
    }
}
