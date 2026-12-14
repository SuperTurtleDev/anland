package com.anlandnext.awl;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.Menu;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.io.InputStream;
import java.util.Map;

/** Plugin list: settings, opt-in automatic startup and package management. */
public final class AwlPluginSettingsActivity extends Activity {
    private boolean page;
    @Override protected void onCreate(Bundle state){super.onCreate(state);showCatalog();}
    private int dp(int value){return Math.round(value*getResources().getDisplayMetrics().density);}
    private LinearLayout layout(String title){
        setTitle(title);LinearLayout content=new LinearLayout(this);content.setOrientation(LinearLayout.VERTICAL);
        int padding=dp(20);content.setPadding(padding,padding,padding,padding);
        ScrollView scroll=new ScrollView(this);scroll.addView(content);setContentView(scroll);return content;
    }
    private void text(LinearLayout parent,String text){text(parent,text,Color.GRAY);}
    private void text(LinearLayout parent,String text,int color){
        TextView view=new TextView(this);view.setText(text);view.setTextSize(14);view.setTextColor(color);
        view.setPadding(0,dp(4),0,dp(4));parent.addView(view);
    }
    private void selectable(View view){
        TypedValue value=new TypedValue();
        if(getTheme().resolveAttribute(android.R.attr.selectableItemBackground,value,true) && value.resourceId!=0)
            view.setBackgroundResource(value.resourceId);
    }
    private View divider(){
        View line=new View(this);line.setBackgroundColor(Color.argb(31,0,0,0));
        line.setLayoutParams(new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,1));
        return line;
    }
    private void showCatalog(){
        page=false;LinearLayout content=layout(getString(R.string.awl_plugins_title));
        Button install=new Button(this);install.setText(R.string.awl_plugins_import);content.addView(install);
        install.setOnClickListener(v->{
            Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(pick,1);
        });
        text(content,getString(R.string.awl_plugins_hint));
        AwlPlugins.Catalog catalog=AwlPlugins.catalog(this);
        if(catalog.entries.isEmpty()){
            TextView empty=new TextView(this);empty.setText(R.string.awl_plugins_empty);empty.setTextSize(16);
            empty.setGravity(Gravity.CENTER);empty.setPadding(0,dp(48),0,dp(48));content.addView(empty);
        }else{
            for(int i=0;i<catalog.entries.size();i++){
                if(i>0)content.addView(divider());
                content.addView(row(catalog.entries.get(i)));
            }
        }
        if(!catalog.errors.isEmpty()){
            TextView header=new TextView(this);header.setText(R.string.awl_plugins_errors_title);
            header.setTypeface(Typeface.DEFAULT_BOLD);header.setPadding(0,dp(24),0,dp(4));content.addView(header);
            for(String message:catalog.failedBuiltins)text(content,message,Color.rgb(176,0,32));
            for(Map.Entry<String,String> failure:catalog.failedPackages.entrySet()){
                String id=failure.getKey();
                text(content,id+": "+failure.getValue(),Color.rgb(176,0,32));
                if(AwlPlugins.validId(id)){
                    Button remove=new Button(this);
                    remove.setText(getString(R.string.awl_plugins_delete_failed,id));
                    remove.setOnClickListener(v->confirmDelete(id,id));
                    content.addView(remove);
                }
            }
        }
    }
    private View row(AwlPlugins.Entry entry){
        LinearLayout row=new LinearLayout(this);row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);row.setPadding(dp(16),dp(14),dp(16),dp(14));selectable(row);

        LinearLayout labels=new LinearLayout(this);labels.setOrientation(LinearLayout.VERTICAL);
        TextView title=new TextView(this);title.setText(entry.title);title.setTextSize(17);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        if(entry.disabled)title.setTextColor(Color.GRAY);
        labels.addView(title);

        StringBuilder meta=new StringBuilder(entry.id);
        if(entry.bundled)meta.append(" · ").append(getString(R.string.awl_plugins_bundled));
        if(entry.disabled)meta.append(" · ").append(getString(R.string.awl_plugins_state_disabled));
        else if(!entry.pages.isEmpty()){
            int count=entry.pages.size();
            meta.append(" · ").append(getResources().getQuantityString(R.plurals.awl_plugins_settings_count,count,count));
        }
        TextView detail=new TextView(this);detail.setText(meta);detail.setTextSize(13);detail.setTextColor(Color.GRAY);
        detail.setPadding(0,dp(4),0,0);labels.addView(detail);
        row.setOnClickListener(v->openSettings(entry));
        if(entry.canAutoStart){
            Switch start=new Switch(this);
            start.setText(R.string.awl_plugins_auto);
            start.setContentDescription(getString(R.string.awl_plugins_auto_description,entry.title));
            start.setMinHeight(dp(48));
            start.setChecked(AwlPlugins.autoStart(this,entry.id));
            start.setOnCheckedChangeListener((v,on)->AwlPlugins.setAutoStart(this,entry.id,on));
            labels.addView(start);
            if(entry.pages.isEmpty())row.setOnClickListener(v->start.toggle());
        }
        row.addView(labels,new LinearLayout.LayoutParams(0,LinearLayout.LayoutParams.WRAP_CONTENT,1f));

        if(!entry.disabled && !entry.pages.isEmpty()){
            TextView arrow=new TextView(this);arrow.setText("\u203A");arrow.setTextSize(22);
            arrow.setTextColor(Color.GRAY);arrow.setPadding(dp(12),0,0,0);row.addView(arrow);
        }

        row.setOnLongClickListener(v->{advancedMenu(v,entry);return true;});
        return row;
    }
    private void openSettings(AwlPlugins.Entry entry){
        if(entry.disabled){
            Toast.makeText(this,R.string.awl_plugins_disabled_hint,Toast.LENGTH_SHORT).show();return;
        }
        if(entry.pages.isEmpty()){
            Toast.makeText(this,R.string.awl_plugins_no_settings,Toast.LENGTH_SHORT).show();return;
        }
        if(entry.pages.size()==1){openPage(entry.pages.get(0));return;}
        String[] titles=new String[entry.pages.size()];
        for(int i=0;i<titles.length;i++)titles[i]=entry.pages.get(i).title;
        new AlertDialog.Builder(this).setTitle(R.string.awl_plugins_choose_page)
                .setItems(titles,(dialog,which)->openPage(entry.pages.get(which))).show();
    }
    private void openPage(AwlPlugins.Page setting){
        try{page=true;LinearLayout holder=layout(setting.title);View child=setting.create(this);holder.addView(child);}
        catch(RuntimeException | LinkageError e){showCatalog();error(e);}
    }
    private void advancedMenu(View anchor,AwlPlugins.Entry entry){
        PopupMenu menu=new PopupMenu(this,anchor);
        menu.getMenu().add(Menu.NONE,1,Menu.NONE,entry.disabled?R.string.awl_plugins_enable:R.string.awl_plugins_disable);
        if(!entry.bundled)menu.getMenu().add(Menu.NONE,2,Menu.NONE,R.string.awl_plugins_delete);
        menu.setOnMenuItemClickListener(item->{
            if(item.getItemId()==1){
                AwlPlugins.setEnabled(this,entry.id,entry.disabled);
                showCatalog();
                Toast.makeText(this,getString(entry.disabled?R.string.awl_plugins_enabled_toast:R.string.awl_plugins_disabled_toast,entry.title),Toast.LENGTH_SHORT).show();
            }else if(item.getItemId()==2){
                confirmDelete(entry.id,entry.title);
            }
            return true;
        });
        menu.show();
    }
    private void confirmDelete(String id,String title){
        new AlertDialog.Builder(this).setTitle(R.string.awl_plugins_delete_title)
                .setMessage(getString(R.string.awl_plugins_delete_message,title,id))
                .setPositiveButton(R.string.awl_plugins_delete,(dialog,which)->{
                    try{
                        AwlPlugins.remove(this,id);showCatalog();
                        Toast.makeText(this,getString(R.string.awl_plugins_deleted,title),Toast.LENGTH_SHORT).show();
                    }catch(RuntimeException e){error(e);}
                })
                .setNegativeButton(android.R.string.cancel,null).show();
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request!=1 || result!=RESULT_OK || data==null || data.getData()==null)return;
        try(InputStream in=getContentResolver().openInputStream(data.getData())){
            if(in==null)throw new IllegalArgumentException(getString(R.string.awl_plugins_open_failed));
            String id=AwlPlugins.install(this,in);showCatalog();Toast.makeText(this,getString(R.string.awl_plugins_imported,id),Toast.LENGTH_SHORT).show();
        }catch(Exception | LinkageError e){error(e);}
    }
    private void error(Throwable e){
        Log.e("AwlPlugins","Plugin import",e);
        new AlertDialog.Builder(this).setTitle(R.string.awl_plugins_error).setMessage(e.toString()).setPositiveButton(android.R.string.ok,null).show();
    }
    @Override public void onBackPressed(){if(page)showCatalog();else super.onBackPressed();}
}
