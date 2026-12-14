package net.runelite.client.ui;

import javax.inject.Inject;
import javax.inject.Singleton;
import javax.swing.SwingUtilities;

/**
 * Host replacement for RuneLite's {@code net.runelite.client.ui.ClientToolbar}.
 *
 * <p>Since RuneLite 1.13.10, upstream's {@code ClientToolbar} delegates to its new
 * {@link Sidebar}, which is built on FlatLaf and the desktop Swing shell this port
 * strips. The Android host keeps the {@code JTabbedPane} sidebar inside its
 * {@link ClientUI} shim, so this class restores the pre-1.13.10 delegation to
 * {@code ClientUI}.
 */
@Singleton
public class ClientToolbar
{
	private final ClientUI clientUI;

	@Inject
	private ClientToolbar(final ClientUI clientUI)
	{
		this.clientUI = clientUI;
	}

	public void addNavigation(NavigationButton button)
	{
		SwingUtilities.invokeLater(() -> clientUI.addNavigation(button));
	}

	public void removeNavigation(final NavigationButton button)
	{
		SwingUtilities.invokeLater(() -> clientUI.removeNavigation(button));
	}

	public void openPanel(NavigationButton button)
	{
		assert SwingUtilities.isEventDispatchThread() : "must be on EDT";
		clientUI.openPanel(button, true);
	}
}
