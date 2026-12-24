package com.shizuku.toolbox.ui;

import android.os.Bundle;

import androidx.appcompat.app.AppCompatActivity;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentManager;
import androidx.fragment.app.FragmentTransaction;

import com.google.android.material.bottomnavigation.BottomNavigationView;
import com.shizuku.toolbox.R;

public class MainActivity extends AppCompatActivity {

    private static final String TAG_OVERVIEW = "overview";
    private static final String TAG_PLUGINS = "plugins";
    private static final String TAG_AUTOMATION = "automation";
    private static final String TAG_TERMINAL = "terminal";
    private static final String TAG_MCP = "mcp";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        BottomNavigationView nav = findViewById(R.id.bottom_nav);
        nav.setOnItemSelectedListener(item -> {
            showFragment(item.getItemId());
            return true;
        });

        if (savedInstanceState == null) {
            nav.setSelectedItemId(R.id.nav_overview);
        } else {
            showFragment(nav.getSelectedItemId());
        }
    }

    private void showFragment(int itemId) {
        String tag;
        if (itemId == R.id.nav_apps) {
            tag = TAG_PLUGINS;
        } else if (itemId == R.id.nav_automation) {
            tag = TAG_AUTOMATION;
        } else if (itemId == R.id.nav_terminal) {
            tag = TAG_TERMINAL;
        } else if (itemId == R.id.nav_mcp) {
            tag = TAG_MCP;
        } else {
            tag = TAG_OVERVIEW;
        }

        FragmentManager fm = getSupportFragmentManager();
        Fragment target = fm.findFragmentByTag(tag);
        if (target == null) {
            if (TAG_PLUGINS.equals(tag)) {
                target = new PluginsFragment();
            } else if (TAG_AUTOMATION.equals(tag)) {
                target = new AutomationFragment();
            } else if (TAG_TERMINAL.equals(tag)) {
                target = new TerminalFragment();
            } else if (TAG_MCP.equals(tag)) {
                target = new McpFragment();
            } else {
                target = new OverviewFragment();
            }
        }

        if (target.isAdded() && !target.isHidden()) {
            return;
        }

        FragmentTransaction tx = fm.beginTransaction();
        for (Fragment fragment : fm.getFragments()) {
            if (fragment != target && !fragment.isHidden()) {
                tx.hide(fragment);
            }
        }
        if (target.isAdded()) {
            tx.show(target);
        } else {
            tx.add(R.id.fragment_container, target, tag);
        }
        tx.commit();
    }
}
