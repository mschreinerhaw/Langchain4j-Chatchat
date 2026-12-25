import { CircleCheck } from '@element-plus/icons-vue';
import { ElMessage } from 'element-plus';
import { fetchCaptcha, login } from '../../services/session';
import '../../styles/views/login.css';

const accountKey = 'chatchat.mcp.admin.rememberedUser';

export default {
  name: 'LoginView',
  components: { CircleCheck },
  emits: ['authenticated'],
  data() {
    return {
      publicPath: import.meta.env.BASE_URL || './',
      username: '',
      password: '',
      remember: false,
      error: '',
      busy: false,
      challenge: null,
      captcha: '',
      refreshing: false
    };
  },
  mounted() {
    try {
      this.username = localStorage.getItem(accountKey) || '';
      this.remember = !!this.username;
    } catch { /* Storage is optional. */ }
    this.refreshCaptcha();
  },
  methods: {
    showHelp() {
      ElMessage.info('忘记密码请联系管理员');
    },
    async refreshCaptcha() {
      if (this.refreshing) return;
      this.refreshing = true;
      this.challenge = null;
      this.captcha = '';
      if (!this.busy) this.error = '';
      try {
        this.challenge = await fetchCaptcha();
      } catch {
        this.error = '验证码加载失败，请点击重试';
      } finally {
        this.refreshing = false;
      }
    },
    async submit() {
      if (this.busy || this.refreshing || !this.challenge) return;
      this.error = '';
      this.busy = true;
      try {
        const user = await login(this.username, this.password, this.challenge.id, this.captcha);
        try {
          if (this.remember) localStorage.setItem(accountKey, this.username);
          else localStorage.removeItem(accountKey);
        } catch { /* Do not interrupt login when storage is disabled. */ }
        this.$emit('authenticated', user);
      } catch (error) {
        this.error = error.message || '登录失败';
        await this.refreshCaptcha();
      } finally {
        this.busy = false;
      }
    }
  }
};
