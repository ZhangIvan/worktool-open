package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.fake.FakeExecutorNode
import cn.worktool.open.feature.executor.fixture.SendTextWorld
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.CommandRunner
import cn.worktool.open.feature.executor.runtime.ExecutionStatus
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import org.junit.Assert.*
import org.junit.Test

class SendTextEvidenceTest {
    private fun noOpSend(history: Boolean, clearInput: Boolean = false): SendTextWorld {
        val world = SendTextWorld(targetRoom = "synthetic-target", content = "synthetic-body", chatOpens = false)
        world.driver.onClick(world.home.screen, world.home.conversationNodes[world.targetRoom]!!) {
            push(world.chat.screen)
        }
        if (history) world.chat.messageList.add(FakeExecutorNode(
            initialText = world.content, cls = "android.widget.TextView"))
        world.driver.onClick(world.chat.screen, world.chat.sendNode!!) {
            if (clearInput) world.chat.inputNode.textValue = null
        }
        return world
    }

    private fun run(world: SendTextWorld) = CommandRunner(world.driver, world.gate).execute(
        CommandIntent.SendText(world.targetRoom, world.content),
        ExecutorRegistry.of(SendTextExecutor(timeouts = StepTimeouts(awaitNodeMs = 300, pollMs = 100))))

    @Test fun `historical identical TextView cannot prove a new send`() {
        val world = noOpSend(history = true)
        assertNotEquals(ExecutionStatus.SUCCEEDED, run(world).status)
    }

    @Test fun `cleared input plus old TextView cannot prove a new send`() {
        val world = noOpSend(history = true, clearInput = true)
        assertNotEquals(ExecutionStatus.SUCCEEDED, run(world).status)
    }

    @Test fun `input text alone cannot prove a send control`() {
        val world = noOpSend(history = false)
        assertNotEquals(ExecutionStatus.SUCCEEDED, run(world).status)
    }

    @Test fun `missing trusted adapter refuses before navigation or input`() {
        val world = noOpSend(history = true)
        run(world)
        assertTrue(world.driver.actionLog.isEmpty())
        assertNull(world.chat.inputNode.textValue)
    }
}
