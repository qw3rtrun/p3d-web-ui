package org.qw3rtrun.p3d.jobs.service;

import lombok.RequiredArgsConstructor;
import org.qw3rtrun.p3d.api.files.FileReferences;
import org.qw3rtrun.p3d.api.jobs.JobState;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * A file is held by every job that has not finished with it (#240): {@code QUEUED}, {@code ASSIGNED},
 * {@code RUNNING} and {@code PAUSED} - every non-terminal state - because each of those will still
 * read the bytes, and a job has no foreign key to stop the file going. A terminal job holds nothing:
 * its record keeps the file's name and survives the delete, and re-running it is a new job, which the
 * queue refuses for a file that is gone. A bean of its own over the repository rather than a method of
 * {@link JobServiceImpl}, which depends on the file store - the store depends on this.
 */
@RequiredArgsConstructor
public class JobFileReferences implements FileReferences {

    static final List<JobState> HOLDING = Arrays.stream(JobState.values())
            .filter(state -> !state.isTerminal())
            .toList();

    private final JobRepository repo;

    @Override
    public Optional<Hold> holdOn(UUID fileId) {
        return repo.findFirstByFileIdAndStateInOrderByCreatedAtAsc(fileId, HOLDING)
                .map(job -> new Hold(job.getId(), "job " + job.getId() + " is " + job.getState()
                        + " on this file; cancel it or let it finish before deleting the file"));
    }
}
