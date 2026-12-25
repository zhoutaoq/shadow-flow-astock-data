package io.github.zhoutaoq.shadowflow.biz.auth.model;

/**
 * 用户的外发视图：与 {@link User} 的区别只有一点 —— 不带密码哈希与盐。
 *
 * <p>用户管理页、登录结果都要把用户回传给浏览器，直接用实体类会把哈希一起发出去，
 * 这里显式收一道口子。
 */
public class UserView {

    private Long id;
    private String username;
    private String role;
    private boolean enabled;
    private boolean admin;
    /** VIP 标识：创新功能的写操作门槛（用户管理页展示与切换） */
    private boolean vip;
    /** GitHub 登录名；未绑定三方账号时为 null */
    private String githubLogin;
    /** 是否已绑定 GitHub（按 githubId 判，登录名可能为空串） */
    private boolean githubBound;
    private String createTime;
    private String updateTime;
    private String lastLoginTime;

    public static UserView of(User u) {
        if (u == null) {
            return null;
        }
        UserView v = new UserView();
        v.setId(u.getId());
        v.setUsername(u.getUsername());
        v.setRole(u.getRole());
        v.setEnabled(u.isEnabled());
        v.setAdmin(u.isAdmin());
        v.setVip(u.isVip());
        v.setGithubLogin(u.getGithubLogin());
        v.setGithubBound(u.getGithubId() != null && !u.getGithubId().trim().isEmpty());
        v.setCreateTime(u.getCreateTime());
        v.setUpdateTime(u.getUpdateTime());
        v.setLastLoginTime(u.getLastLoginTime());
        return v;
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getRole() {
        return role;
    }

    public void setRole(String role) {
        this.role = role;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isAdmin() {
        return admin;
    }

    public void setAdmin(boolean admin) {
        this.admin = admin;
    }

    public boolean isVip() {
        return vip;
    }

    public void setVip(boolean vip) {
        this.vip = vip;
    }

    public String getGithubLogin() {
        return githubLogin;
    }

    public void setGithubLogin(String githubLogin) {
        this.githubLogin = githubLogin;
    }

    public boolean isGithubBound() {
        return githubBound;
    }

    public void setGithubBound(boolean githubBound) {
        this.githubBound = githubBound;
    }

    public String getCreateTime() {
        return createTime;
    }

    public void setCreateTime(String createTime) {
        this.createTime = createTime;
    }

    public String getUpdateTime() {
        return updateTime;
    }

    public void setUpdateTime(String updateTime) {
        this.updateTime = updateTime;
    }

    public String getLastLoginTime() {
        return lastLoginTime;
    }

    public void setLastLoginTime(String lastLoginTime) {
        this.lastLoginTime = lastLoginTime;
    }
}
