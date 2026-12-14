package com.adxlink;

import android.app.Activity;
import android.app.Fragment;
import android.app.FragmentManager;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;

/** Owns the in-game lobby and routes Android activity results back to it. */
public final class LobbyHost extends Fragment {
    private static final String TAG = "adxlink-lobby";
    private LinkActivity lobby;

    static LobbyHost find(Activity game) {
        return (LobbyHost) game.getFragmentManager().findFragmentByTag(TAG);
    }

    static void show(Activity game, boolean dan) {
        FragmentManager fragments = game.getFragmentManager();
        if (Build.VERSION.SDK_INT >= 26 && fragments.isStateSaved()) return;
        LobbyHost host = find(game);
        if (host == null) {
            host = new LobbyHost();
            Bundle args = new Bundle();
            args.putBoolean("dan", dan);
            host.setArguments(args);
            fragments.beginTransaction().add(host, TAG).commit();
            fragments.executePendingTransactions();
        }
        host.lobby.show(dan);
        LinkApp.refreshGameEntry();
    }

    boolean showResult() {
        if (lobby == null || !lobby.hasRound()) return false;
        lobby.show(null);
        return true;
    }

    boolean isLobbyVisible() {
        return lobby != null && lobby.isVisible();
    }

    @Override public void onActivityCreated(Bundle saved) {
        super.onActivityCreated(saved);
        lobby = new LinkActivity(getActivity(), this, getArguments().getBoolean("dan"), saved);
        if (saved != null && saved.getBoolean("visible")) lobby.show(null);
    }

    @Override public void onResume() {
        super.onResume();
        if (lobby != null) lobby.resume();
    }

    @Override public void onPause() {
        if (lobby != null) lobby.pause();
        super.onPause();
    }

    @Override public void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        if (lobby != null) lobby.saveInstanceState(state);
    }

    @Override public void onActivityResult(int request, int result, Intent data) {
        if (lobby != null) lobby.onActivityResult(request, result, data);
    }

    @Override public void onDestroyView() {
        if (lobby != null) {
            lobby.destroy();
            lobby = null;
        }
        super.onDestroyView();
    }
}
