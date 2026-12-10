---
name: managing-game-ai
description: Maintains Four Banners rules-based AI and alliance cooperation. Use when changing bot decisions, alliance objectives, army readiness, or coordinated movement.
---

# Rules-based game AI

The game server controls bots without model calls. This skill documents policy for developers; the runtime executes Java rules, not this Markdown.

- Use `AiPilotService` for the bot's own economy and formation. Use `AllianceAiService` for public-map strategy, member readiness and coordinated movement. Execute through the existing validated economy and army commands; do not grant resources or bypass combat admission.
- Read only the bot's own economy, its alliance objectives, and public city/army/movement information. Do not inspect opponents' resources, queued jobs or private objectives to make decisions.
- Alliance objectives are advisory: accept, partially contribute, or decline with a persisted reason. Never automate human armies. An AI may lead an alliance, but its authority is the same as a human leader's.
- Prefer reinforcing threatened friendly cities, then expansion against reachable neutral cities. Retain weak, underfed or unavailable armies and keep developing resources and troops. Form armies across five slots.
- Coordinate by arrival timestamp, accounting for each army's speed and friendly intermediate cities. A missed departure fails instead of sending late troops. Never recall an existing march or move an army out of active combat.
- Repeated ticks must not duplicate assignments or commands. Persist objectives and assignments before execution so restarting resumes from database state.

Current tuning lives in `AllianceAiService`: review every 30 seconds, strategy every 30 minutes, execution ticks every 2 seconds. Minimum readiness is 500 soldiers and three attacks of food. New bot armies also wait for 500 soldiers before formation. Contribution quota is rounded up from 25% + 10% per priority point. Neutral attacks require estimated coalition strength of at least 1.15× defenders; enemy-country attacks require 1.6×, with a further 1.25× margin for incoming hostiles. These are provisional balancing choices. DEFEND deploys reinforcements, not a permanent replenishment service.

Validate policy changes against `AllianceTest` on disposable PostgreSQL: partial contribution/refusal, human-army exclusion, leader/country permissions, synchronized different-speed arrivals, cancellation and missed deadlines. Run the full Maven suite before delivery. Do not enable paid inference or Amp schedules as a substitute for the server scheduler.
