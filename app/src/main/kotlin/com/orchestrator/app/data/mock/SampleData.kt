package com.orchestrator.app.data.mock

/** Everything the mock-up shows on first launch. None of this is real data. */
internal fun sampleState() =
  MockState(
    offline = false,
    chats = sampleChats,
    agents = sampleAgents,
    runs = sampleRuns,
    automations = sampleAutomations,
    keys =
      listOf(
        ProviderKey(Provider.CLAUDE, "7Qx2", KeyStatus.VALID, "Checked 2 hours ago"),
        ProviderKey(Provider.CHATGPT, "m9Ta", KeyStatus.VALID, "Checked yesterday"),
      ),
    importJob = null,
    monthlyLimitCents = 2500,
    spentByProviderCents = mapOf(Provider.CLAUDE to 842, Provider.CHATGPT to 513, Provider.GEMINI to 0),
  )

private val sampleChats =
  listOf(
    Chat(
      id = "chat-launch",
      title = "Launch plan for the bakery",
      provider = Provider.CLAUDE,
      updated = "12 min ago",
      messages =
        listOf(
          Message("m1", MessageRole.USER, "Help me plan the first month after opening a small bakery."),
          Message(
            "m2",
            MessageRole.ASSISTANT,
            "Start with three things: a short opening menu, a soft launch for neighbours, and one simple way to collect feedback. Week one should test how much you can really bake each morning.",
            Provider.CLAUDE,
            costCents = 2,
          ),
          Message("m3", MessageRole.USER, "What should the opening menu look like?"),
          Message(
            "m4",
            MessageRole.ASSISTANT,
            "Keep it to about eight items: two breads, three pastries, two savoury bakes and one seasonal special. A short menu means less waste, and you learn quickly what sells.",
            Provider.CLAUDE,
            costCents = 2,
          ),
        ),
    ),
    Chat(
      id = "chat-spanish",
      title = "Spanish practice for travel",
      provider = Provider.CHATGPT,
      updated = "Yesterday",
      messages =
        listOf(
          Message("m1", MessageRole.USER, "Quiz me on ordering food in Spanish."),
          Message(
            "m2",
            MessageRole.ASSISTANT,
            "Let's start: how would you ask for the bill at a restaurant?",
            Provider.CHATGPT,
            costCents = 1,
          ),
        ),
    ),
    Chat(
      id = "chat-garden",
      title = "Vegetable garden layout",
      provider = Provider.CHATGPT,
      updated = "14 Mar 2025",
      importedFrom = Provider.CHATGPT,
      messages =
        listOf(
          Message("m1", MessageRole.USER, "How should I lay out raised beds for tomatoes and beans?"),
          Message(
            "m2",
            MessageRole.ASSISTANT,
            "Put tall plants like tomatoes on the north side, so they don't shade the beans. Leave about 60 cm between beds.",
            Provider.CHATGPT,
          ),
        ),
    ),
    Chat(
      id = "chat-budget",
      title = "Household budget review",
      provider = Provider.CLAUDE,
      updated = "2 Feb 2025",
      importedFrom = Provider.CLAUDE,
      messages =
        listOf(
          Message("m1", MessageRole.USER, "Which regular costs should I review first?"),
          Message(
            "m2",
            MessageRole.ASSISTANT,
            "Begin with subscriptions and insurance: they renew quietly, and are often the easiest to reduce.",
            Provider.CLAUDE,
          ),
        ),
    ),
  )

private val sampleAgents =
  listOf(
    Agent(
      id = "agent-research",
      name = "Research assistant",
      purpose = "Finds sources on a topic and writes a short, referenced summary.",
      provider = Provider.CLAUDE,
      tools = listOf("Web search", "Save to notes"),
      monthlyBudgetCents = 500,
      spentCents = 184,
    ),
    Agent(
      id = "agent-inbox",
      name = "Inbox helper",
      purpose = "Sorts new email and drafts replies. Nothing gets sent until you approve it.",
      provider = Provider.CHATGPT,
      tools = listOf("Read email", "Draft and send email"),
      monthlyBudgetCents = 300,
      spentCents = 96,
    ),
    Agent(
      id = "agent-team",
      name = "Newsletter team",
      purpose = "A manager divides each issue between a researcher and a writer, then checks the result.",
      provider = Provider.CLAUDE,
      tools = listOf("Web search", "Shared team memory"),
      monthlyBudgetCents = 800,
      spentCents = 251,
      team =
        listOf(
          TeamMember("Manager", Provider.CLAUDE),
          TeamMember("Researcher", Provider.GEMINI),
          TeamMember("Writer", Provider.CHATGPT),
        ),
    ),
  )

private val sampleRuns =
  listOf(
    Run(
      id = "run-email",
      agentId = "agent-inbox",
      title = "Reply to a supplier about Friday's delivery",
      started = "8 min ago",
      status = RunStatus.WAITING,
      costCents = 3,
      steps =
        listOf(
          RunStep("Read the new email", StepKind.TOOL, StepStatus.DONE, "One email from a flour supplier."),
          RunStep("Draft a reply", StepKind.AI, StepStatus.DONE, "Confirms the delivery on Friday morning."),
          RunStep(
            "Send the reply",
            StepKind.APPROVAL,
            StepStatus.WAITING_FOR_APPROVAL,
            approvalDetail =
              "“Thanks, Friday morning works for us. Please deliver before 8am.” will be sent to the supplier.",
          ),
          RunStep("File the email", StepKind.TOOL),
        ),
    ),
    Run(
      id = "run-sources",
      agentId = "agent-research",
      title = "Compare ovens for a small bakery",
      started = "Yesterday",
      status = RunStatus.DONE,
      costCents = 14,
      steps =
        listOf(
          RunStep("Search the web", StepKind.TOOL, StepStatus.DONE, "Found 9 sources."),
          RunStep("Pick the best sources", StepKind.AI, StepStatus.DONE, "Kept 4 sources."),
          RunStep("Write the summary", StepKind.AI, StepStatus.DONE, "A one-page comparison of 3 ovens."),
          RunStep("Save to notes", StepKind.TOOL, StepStatus.DONE, "Saved."),
        ),
    ),
  )

internal fun stepsForNewRun(agent: Agent): List<RunStep> =
  if (agent.team.isNotEmpty()) {
    listOf(
      RunStep("Manager divides up the work", StepKind.AI, output = "Assigned research and writing."),
      RunStep("Researcher gathers material", StepKind.TOOL, output = "Collected 6 stories."),
      RunStep("Writer drafts the issue", StepKind.AI, output = "Draft of 400 words."),
      RunStep(
        "Publish the issue",
        StepKind.APPROVAL,
        approvalDetail = "The draft issue will go out to your sample mailing list.",
      ),
    )
  } else {
    listOf(
      RunStep("Gather what's needed", StepKind.TOOL, output = "Found the sample material."),
      RunStep("Work on the task", StepKind.AI, output = "Finished a sample result."),
      RunStep(
        "Save the result",
        StepKind.APPROVAL,
        approvalDetail = "The sample result will be saved to your notes.",
      ),
    )
  }

private val sampleAutomations =
  listOf(
    Automation(
      id = "auto-brief",
      name = "Morning news brief",
      trigger = "Every day at 7:00",
      enabled = true,
      lastRun = "Today, 7:00",
      steps =
        listOf(
          AutomationStep("Every day at 7:00", StepKind.TRIGGER),
          AutomationStep("Search for news on your topics", StepKind.TOOL),
          AutomationStep("Summarise the top five stories", StepKind.AI),
          AutomationStep("Send to a chat", StepKind.TOOL),
        ),
      history =
        listOf(
          AutomationRun("Today, 7:00", "Finished, 2¢", true),
          AutomationRun("Yesterday, 7:00", "Finished, 2¢", true),
          AutomationRun("Tuesday, 7:00", "Stopped: provider didn't respond", false),
        ),
    ),
    Automation(
      id = "auto-orders",
      name = "New order follow-up",
      trigger = "When a website order arrives",
      enabled = true,
      lastRun = "Yesterday, 16:42",
      steps =
        listOf(
          AutomationStep("When a website order arrives", StepKind.TRIGGER),
          AutomationStep("If the order is over $50", StepKind.CONDITION),
          AutomationStep("Draft a thank-you note", StepKind.AI),
          AutomationStep("Ask you before sending", StepKind.APPROVAL),
        ),
      history = listOf(AutomationRun("Yesterday, 16:42", "Finished, 1¢", true)),
    ),
    Automation(
      id = "auto-spend",
      name = "Weekly spending review",
      trigger = "Every Sunday at 18:00",
      enabled = false,
      lastRun = "Never",
      steps =
        listOf(
          AutomationStep("Every Sunday at 18:00", StepKind.TRIGGER),
          AutomationStep("Add up this week's AI costs", StepKind.TOOL),
          AutomationStep("Explain any big changes", StepKind.AI),
        ),
      history = emptyList(),
    ),
  )
