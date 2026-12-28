# Task statuses

Drawn by `RulesTest` from what the board really allows. Do not edit: run `./gradlew :server:test` and copy `server/build/task-states.md` here.

```mermaid
stateDiagram-v2
    [*] --> queued: added
    queued --> running: claim, when what it needs works and what it waits for is done
    queued --> review: with a question
    queued --> done
    queued --> failed
    queued --> cancelled
    running --> queued: retry, progress and times cleared
    running --> review: with a question
    running --> done
    running --> failed
    running --> cancelled
    review --> queued: retry, progress and times cleared
    review --> running: answered, carry on
    review --> done
    review --> failed
    review --> cancelled
    done --> queued: retry, progress and times cleared
    done --> review: with a question
    done --> failed
    done --> cancelled
    failed --> queued: retry, progress and times cleared
    failed --> review: with a question
    failed --> done
    failed --> cancelled
    cancelled --> queued: retry, progress and times cleared
    cancelled --> review: with a question
    cancelled --> done
    cancelled --> failed
```

Refused: done to running, failed to running, cancelled to running (set it back to queued first).
A claim works from queued only, so two agents can never both start one task.

Always true, checked after each of thousands of random steps:
- a done task is at 100% and has a start and an end
- a done task has its work attached, or a person said it is done
- a running task has started and not ended
- a queued task has neither started nor ended
- a failed or cancelled task has an end
- a task in review asks something, and only a task in review offers answers
- token counts and cost never go down
- a task's id, run, key and what it waits for never change
- what is saved in the file is what the board shows
