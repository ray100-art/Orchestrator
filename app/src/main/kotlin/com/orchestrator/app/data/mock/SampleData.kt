package com.orchestrator.app.data.mock

/** Everything the mock-up shows on first launch. None of this is real data. */
internal fun sampleState() =
  MockState(
    offline = false,
    chats = sampleChats,
    automations = sampleAutomations,
    keys =
      listOf(
        ProviderKey(Provider.CLAUDE, "7Qx2", KeyStatus.VALID, "Checked 2 hours ago"),
        ProviderKey(Provider.CHATGPT, "m9Ta", KeyStatus.VALID, "Checked yesterday"),
      ),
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
