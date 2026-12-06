# Phase 5: teams

## Goal

An agent can lead a team. The lead hands parts of a task to member agents, each with its own instructions, model and budget, and puts their answers together.

## Study

CrewAI's team model (MIT) has these parts:
- roles
- a manager that delegates
- a "delegate work" tool that gives a co-worker a task and returns its answer

Orchestrator keeps only the delegation idea, built on the phase 4 LangGraph loop. It adds no new dependency.

## Design

- **Membership:** an agent's `member_ids` lists the agents in its team, up to 10. Each member must belong to the same person, and an agent can't be in its own team.
- **Asking a member:** to the lead, each member is one more tool, `ask__<name>`, which takes a single `task` argument.
- **The member's run:** asking a member starts a run of the member's own. It is linked to the lead's run and step (`parent_run_id`, `parent_step_key`, unique together), and the step records it as `child_run_id`.
- **Where it runs:** the member's run is worked on inside the lead's `act` step. Its answer, or why it couldn't finish, becomes the tool's result.
- **No pausing:** a member never pauses for approval. Tools that ask first aren't offered to it, and neither are members of its own, so teams are one level deep.
- **Budgets:** tokens count against each agent's own monthly budget. The lead's time limit covers its members' work.
- **Limits:** a team counts once towards the three runs working at once.
- **Restarts:** after a restart only lead runs are resumed. The lead's step finds the member's existing run by its step key and carries it on, so it doesn't start a second one.
- **Stopping:** stopping a member's run stops the whole team. Stopping or failing a lead stops its members.
- **Lists:** member runs don't appear in run lists. They open from the lead's step.
- **Deleting:** a member's run can't be deleted on its own (`part_of_team_run`). It goes when the lead's run is deleted.

## App

- Agent detail lists the team.
- The edit screen picks members from the person's other agents.
- A step that asked a member has "See its steps", and a member's run links back to the lead's run.
- The preview has a sample team: Research assistant asks Writer.

## Checks

- Backend tests cover these cases (`tests/test_teams.py`):
  - membership rules
  - the lead using a member's answer
  - per-agent token counts
  - members not getting ask-first tools
  - a member out of budget
  - a bad request to a member
  - stopping and deleting
  - carrying on after a restart with no duplicate member run
- App unit tests cover parsing, saving members, opening a member's run, and removing a deleted member from teams.

## To check by hand

On an emulator, open Research assistant's waiting run, tap "See its steps" on "Asked Writer", then open the lead's run again.
